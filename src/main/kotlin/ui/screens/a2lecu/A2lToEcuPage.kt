package ui.screens.a2lecu

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.unit.dp
import data.parser.a2l.EcuEntry
import data.parser.ecu.EcuFile
import data.project.Car
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.TqPicker
import ui.components.tq.TqSearchField
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.screens.logger.EcuSaveBar
import ui.screens.logger.Labelled
import ui.screens.logger.LoggerChannels
import ui.screens.logger.LoggerDesk
import ui.screens.logger.VariablesSubPageHeader
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

/**
 * "Make from an A2L": the A2L's loggable measurements, saved as an `.ecu` and its `.cfg` presets and handed to the
 * Logger. The car gives the A2L and the part number; [current], the Logger's `.ecu`, the software number and engine.
 * Everything chosen lives in [desk], so it is still there after the page was left.
 */
@Composable
internal fun A2lToEcuPage(desk: LoggerDesk, car: Car?, current: EcuFile?, onBack: () -> Unit) {
    val state by desk.a2l.collectAsState()
    val fileChooser = LocalFileChooser.current
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val carA2l = remember(car?.definitions?.a2l) { car?.definitions?.a2l?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile } }
    LaunchedEffect(carA2l) { carA2l?.let(desk::followCarA2l) }

    val partNumber = state.partNumber ?: car?.partNumber.orEmpty()
    val swNumber = state.swNumber ?: current?.swNumber.orEmpty()
    val engineId = state.engineId ?: current?.engineId.orEmpty()

    Column(Modifier.fillMaxSize().padding(16.dp).testTag("a2l-ecu-page"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        VariablesSubPageHeader("Make from an A2L", onBack)
        Plate(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                var menu by remember { mutableStateOf(false) }
                Labelled("A2L") {
                    TqPicker(
                        value = state.source?.name ?: "Choose an A2L",
                        expanded = menu,
                        onExpandedChange = { menu = it },
                        modifier = Modifier.testTag("a2l-ecu-source"),
                    ) {
                        carA2l?.let { file ->
                            DropdownMenuItem(
                                text = { Text(file.name, style = type.bodyMedium, color = colors.text) },
                                onClick = { menu = false; desk.chooseA2l(file) },
                                modifier = Modifier.testTag("a2l-ecu-source-car"),
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Choose A2L file…", style = type.bodyMedium, color = colors.text) },
                            onClick = {
                                menu = false
                                fileChooser.open("Select A2L File") { it.endsWith(".a2l", ignoreCase = true) }?.let(desk::chooseA2l)
                            },
                            modifier = Modifier.testTag("a2l-ecu-source-choose"),
                        )
                    }
                }
                if (state.entries.isNotEmpty()) {
                    Text(
                        "${LoggerChannels.grouped(state.compuMethodCount)} COMPU_METHODs · ${LoggerChannels.grouped(state.measurementCount)} MEASUREMENTs",
                        style = type.bodySmall, color = colors.text2, modifier = Modifier.testTag("a2l-ecu-parsed"),
                    )
                }
                Spacer(Modifier.weight(1f))
                TqSearchField(
                    state.filter, { text -> desk.editA2l { it.copy(filter = text) } },
                    Modifier.width(260.dp).testTag("a2l-ecu-filter"), placeholder = "Filter variables",
                )
            }
            if (state.parsing) {
                Text("Reading ${state.source?.name.orEmpty()}…", style = type.bodySmall, color = colors.text2)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.error?.let {
                Text(it, style = type.bodyMedium, color = colors.coral, modifier = Modifier.padding(vertical = 8.dp).testTag("a2l-ecu-error"))
            }
            if (state.entries.isEmpty() && !state.parsing && state.error == null) {
                Text(
                    "Choose an A2L to list its variables.",
                    style = type.bodyMedium, color = colors.text3, modifier = Modifier.padding(top = 16.dp).testTag("a2l-ecu-empty"),
                )
            }
            if (state.entries.isNotEmpty()) {
                SignalTable(state.entries, state.filter, Modifier.weight(1f))
            }
        }
        EcuSaveBar(
            tag = "a2l-ecu",
            count = state.entries.size,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
            onPartNumber = { text -> desk.editA2l { it.copy(partNumber = text) } },
            onSwNumber = { text -> desk.editA2l { it.copy(swNumber = text) } },
            onEngineId = { text -> desk.editA2l { it.copy(engineId = text) } },
            canSave = state.entries.isNotEmpty() && !state.saving,
            onSave = {
                val name = listOfNotNull(car?.family?.name, swNumber.takeIf { it.isNotBlank() }).joinToString("_").ifEmpty { "logger" }
                fileChooser.save("Save .ecu File", "$name.ecu")?.let { desk.saveA2l(it, partNumber, swNumber, engineId) }
            },
        )
    }
}

@Composable
private fun SignalTable(entries: List<EcuEntry>, filter: String, modifier: Modifier) {
    val shown = remember(entries, filter) {
        if (filter.isBlank()) entries
        else {
            val q = filter.lowercase()
            entries.filter {
                it.name.lowercase().contains(q) || it.alias.lowercase().contains(q) ||
                    it.comment.lowercase().contains(q) || it.unit.lowercase().contains(q)
            }
        }
    }
    Column(modifier) {
        Row {
            TqTableHeaderCell("Name", Modifier.weight(1.5f))
            TqTableHeaderCell("Alias", Modifier.weight(2f))
            TqTableHeaderCell("Address", Modifier.weight(1f))
            TqTableHeaderCell("Size", Modifier.weight(0.6f))
            TqTableHeaderCell("Unit", Modifier.weight(0.8f))
            TqTableHeaderCell("Factor", Modifier.weight(1f))
            TqTableHeaderCell("Description", Modifier.weight(3f))
        }
        TqTableRowDivider()
        Box(Modifier.weight(1f)) {
            val listState = rememberLazyListState()
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(shown, key = { "${it.name}_${it.address}" }) { entry ->
                    Row(Modifier.fillMaxWidth().testTag("a2l-ecu-row-${entry.name}")) {
                        TqTableCell(entry.name, Modifier.weight(1.5f))
                        TqTableCell(entry.alias, Modifier.weight(2f))
                        TqTableCell("0x${"%06X".format(Locale.ROOT, entry.address)}", Modifier.weight(1f))
                        TqTableCell("${entry.size}", Modifier.weight(0.6f))
                        TqTableCell(entry.unit, Modifier.weight(0.8f))
                        TqTableCell(
                            if (entry.inverse == 1) "1/${formatCompact(entry.factor)}" else formatCompact(entry.factor),
                            Modifier.weight(1f),
                        )
                        TqTableCell(entry.comment, Modifier.weight(3f))
                    }
                    TqTableRowDivider()
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

private fun formatCompact(value: Double): String {
    if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e6) {
        return value.toLong().toString()
    }
    return value.toBigDecimal().stripTrailingZeros().toPlainString()
}
