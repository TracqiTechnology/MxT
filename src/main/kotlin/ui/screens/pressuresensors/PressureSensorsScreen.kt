package ui.screens.pressuresensors

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberPressureSensorsViewModel
import domain.model.med17.PressureSensorReading
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.components.writeQuestion
import ui.theme.TqTheme
import java.util.Locale

private val positions = listOf("Before the throttle", "Manifold")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PressureSensorsScreen(onOpenSetup: () -> Unit) {
    val viewModel = rememberPressureSensorsViewModel()
    val state by viewModel.state.collectAsState()
    val definition = state.definition
    val factorUnit = definition?.interfaceType?.factorUnit.orEmpty()
    val original = definition?.readings(state.matched, useStoredLine = true).orEmpty()
    val changed = state.selected != null && state.selected != state.matched
    val shown = if (changed) definition?.readings(state.selected).orEmpty() else original
    val count = definition?.writeCount ?: 0
    val what = if (count > 0) "$count values" else "pressure sensor values"
    val status = when (val outcome = state.outcome) {
        BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        null -> null
    }
    val pageModifier = Modifier.padding(20.dp).testTag("pressure-sensors-page")
    val content: @Composable ColumnScope.() -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.loading || state.openSetup || definition == null) Kicker("Sensors")
            when {
                state.loading -> Text("Loading pressure sensors…", color = TqTheme.colors.text2)
                state.openSetup || definition == null -> {
                    Text(state.reason.orEmpty(), color = TqTheme.colors.warn, modifier = Modifier.testTag("pressure-sensors-refusal"))
                    if (state.openSetup) TqOutlineButton("Open Setup", onClick = onOpenSetup)
                }
                else -> {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Kicker("Sensors")
                        TqViewPills<Int?>(
                            views = state.presets.map { it.bar },
                            selected = state.selected?.bar,
                            onSelect = { it?.let(viewModel::select) },
                            label = { "$it bar" },
                            optionTag = { "pressure-sensors-$it-bar" },
                            enabled = { state.confirmation == null && !state.busy },
                        )
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val part = state.selected?.part
                        if (maxWidth < 620.dp) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                positions.forEachIndexed { index, name ->
                                    SensorPlate(name, shown.getOrNull(index), part, factorUnit, Modifier.fillMaxWidth())
                                }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                positions.forEachIndexed { index, name ->
                                    SensorPlate(name, shown.getOrNull(index), part, factorUnit, Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (!state.loading && definition != null && definition.issue == null) {
        PageWithWriteBand(
            modifier = pageModifier,
            band = {
                WriteBand(
                    title = "Pressure Sensors",
                    modifier = Modifier.testTag("pressure-sensors-write-band"),
                    what = what,
                    target = state.target,
                    onWrite = { viewModel.requestWrite(state.target) },
                    enabled = state.canWrite,
                    pending = state.busy,
                    reason = state.reason,
                    status = status,
                    values = pressurePreview(if (changed) original else emptyList(), shown, factorUnit),
                )
            },
            content = content,
        )
    } else {
        Column(
            modifier = pageModifier.fillMaxSize().verticalScroll(rememberScrollState()),
            content = content,
        )
    }
    state.confirmation?.let { target ->
        AlertDialog(
            onDismissRequest = viewModel::dismissWrite,
            title = { Text(target.writeQuestion(what)) },
            confirmButton = {
                TqPrimaryButton("Yes", onClick = viewModel::confirmWrite, modifier = Modifier.testTag("write-confirm-yes"))
            },
            dismissButton = { TqOutlineButton("No", onClick = viewModel::dismissWrite) },
        )
    }
}

@Composable
private fun SensorPlate(
    title: String,
    reading: PressureSensorReading?,
    part: String?,
    factorUnit: String,
    modifier: Modifier,
) {
    Plate(modifier) {
        Text(title, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
        if (part != null) SensorRow("Sensor", part)
        if (reading != null) {
            SensorRow("Factor", "${number(reading.factor, factorUnit)} $factorUnit", numeric = true)
            SensorRow("Offset", "${number(reading.offset)} hPa", numeric = true)
            reading.highest?.let { SensorRow("Highest reading", "${number(it)} hPa abs", numeric = true) }
        }
    }
}

@Composable
private fun SensorRow(label: String, value: String, numeric: Boolean = false) {
    TqTableRowDivider()
    Row(Modifier.fillMaxWidth()) {
        TqTableCell(label, Modifier.weight(1f))
        TqTableCell(value, Modifier.weight(1.15f), numeric = numeric)
    }
}

private fun number(value: Double, unit: String = ""): String =
    String.format(Locale.ROOT, if (unit == "hPa/count") "%.4f" else "%.2f", value)

private fun pressurePreview(
    original: List<PressureSensorReading?>,
    shown: List<PressureSensorReading?>,
    factorUnit: String,
): List<WriteBandValue> {
    val shared = shown.size == 2 && shown[0] == shown[1] && original.getOrNull(0) == original.getOrNull(1)
    return shown.mapIndexedNotNull { index, reading ->
        if (reading == null || shared && index > 0) return@mapIndexedNotNull null
        val before = original.getOrNull(index)
        val label = if (shared) "" else "${positions[index]} "
        listOfNotNull(
            WriteBandValue("${label}Factor", before?.factor?.let { number(it, factorUnit) },
                number(reading.factor, factorUnit), factorUnit),
            reading.highest?.let { WriteBandValue("${label}Highest reading", before?.highest?.let { value -> number(value) },
                number(it), "hPa abs") },
        )
    }.flatten()
}
