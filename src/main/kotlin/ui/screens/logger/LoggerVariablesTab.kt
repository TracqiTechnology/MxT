package ui.screens.logger

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.logger.uds.StandardUdsDid
import data.logger.uds.StandardUdsDids
import data.parser.a2l.EcuEntry
import data.parser.ecu.EcuFile
import ecu.api.EcuWorkflowDescriptor.EcuFileSource
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqPicker
import ui.components.tq.TqSearchField
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

/** MED17's zero-configuration channels, read by identifier: there is no file to choose. */
@Composable
internal fun StandardUdsVariablesTab(
    selectedNames: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    stepVariables: LoggerStepVariables,
    onApplySteps: () -> Unit,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    var query by remember { mutableStateOf("") }
    val shown = remember(query) { StandardUdsDids.ALL.matchingStandardDids(query) }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Standard UDS 0x22", style = type.titleMedium, color = colors.text)
            Text(
                "${selectedNames.size} of ${StandardUdsDids.ALL.size} channels",
                style = type.bodyMedium, color = colors.text2, modifier = Modifier.weight(1f).testTag("logger-uds-count"),
            )
            TqSearchField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .width(260.dp)
                    .semantics { contentDescription = "Filter channels" }
                    .testTag("logger-uds-filter"),
                placeholder = "Filter channels",
            )
        }
        Plate(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                StepSelectionButton(stepVariables, onApplySteps)
                TqOutlineButton("Defaults", { onSelectionChange(StandardUdsDids.DEFAULTS.map { it.name }.toSet()) }, modifier = Modifier.testTag("logger-uds-defaults"), size = TqButtonSize.SMALL)
                TqOutlineButton("Select all", { onSelectionChange(StandardUdsDids.ALL.map { it.name }.toSet()) }, modifier = Modifier.testTag("logger-uds-select-all"), size = TqButtonSize.SMALL)
                TqOutlineButton("Clear", { onSelectionChange(emptySet()) }, modifier = Modifier.testTag("logger-uds-clear"), size = TqButtonSize.SMALL)
            }
            StepMissingChannels(stepVariables.missing)
            Row {
                TqTableHeaderCell("", Modifier.width(CHECK_WIDTH))
                TqTableHeaderCell("DID", Modifier.weight(1f))
                TqTableHeaderCell("Name", Modifier.weight(1.5f))
                TqTableHeaderCell("Alias", Modifier.weight(2.5f))
                TqTableHeaderCell("Unit", Modifier.weight(1f))
            }
            TqTableRowDivider()
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        "No matching channels",
                        style = type.bodyMedium,
                        color = colors.text2,
                        modifier = Modifier.testTag("logger-uds-empty"),
                    )
                }
            } else {
                ScrollingRows(shown, key = { it.did }) { spec ->
                    VariableRow(
                        name = spec.name,
                        checked = spec.name in selectedNames,
                        onChecked = { on -> onSelectionChange(if (on) selectedNames + spec.name else selectedNames - spec.name) },
                    ) {
                        TqTableCell("0x${"%04X".format(Locale.ROOT, spec.did)}", Modifier.weight(1f))
                        TqTableCell(spec.name, Modifier.weight(1.5f))
                        TqTableCell(spec.alias, Modifier.weight(2.5f))
                        TqTableCell(spec.unit, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** The variables of the chosen `.ecu` file and which of them are logged; [sources] are the other ways to get one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VariablesTab(
    ecuFilePath: String,
    ecuFile: EcuFile?,
    ecuLoading: Boolean,
    sources: List<EcuFileSource>,
    selectedNames: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    stepVariables: LoggerStepVariables,
    onApplySteps: () -> Unit,
    onSaveAsCfg: (File, List<String>) -> Unit,
    onChooseEcu: (String) -> Unit,
    onOpenPage: (VariablesPage) -> Unit,
) {
    val fileChooser = LocalFileChooser.current
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val choose = {
        fileChooser.open("Select ECU characteristics") { it.endsWith(".ecu", ignoreCase = true) }
            ?.let { onChooseEcu(it.absolutePath) }
        Unit
    }
    val entries = buildList {
        add(EcuEntryAction("Choose .ecu file…", "logger-ecu-choose", choose))
        sources.forEach { source ->
            add(
                when (source) {
                    EcuFileSource.A2L -> EcuEntryAction("Make from an A2L…", "logger-ecu-from-a2l") { onOpenPage(VariablesPage.A2L) }
                    EcuFileSource.BIN_SNIFFER -> EcuEntryAction("Find addresses in a BIN…", "logger-ecu-from-bin") { onOpenPage(VariablesPage.SNIFFER) }
                },
            )
        }
    }
    val fileName = ecuFilePath.takeIf { it.isNotEmpty() }?.let { File(it).name }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ecuLoading) {
            Text("Reading ${fileName.orEmpty()}…", style = type.bodySmall, color = colors.text2)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (ecuFile == null) {
            if (ecuLoading) return@Column
            Plate(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        if (fileName == null) "No .ecu file chosen yet" else "$fileName could not be read",
                        style = type.titleMedium, color = colors.text, modifier = Modifier.testTag("logger-variables-empty"),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        entries.forEachIndexed { i, entry ->
                            val tag = Modifier.testTag(entry.tag)
                            // Choosing a file is the step most cars take; the two makers are the way out without one.
                            if (i == 0) TqPrimaryButton(entry.label, entry.run, tag, size = TqButtonSize.MEDIUM)
                            else TqOutlineButton(entry.label, entry.run, tag, size = TqButtonSize.MEDIUM)
                        }
                    }
                }
            }
            return@Column
        }

        val all = remember(ecuFile) { ecuFile.entries.values.sortedBy { it.name.lowercase() } }
        var query by remember { mutableStateOf("") }
        val shown = remember(all, query) { all.matching(query) }
        var menu by remember { mutableStateOf(false) }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TqPicker(
                value = fileName ?: ".ecu file",
                expanded = menu,
                onExpandedChange = { menu = it },
                modifier = Modifier.testTag("logger-ecu-picker"),
            ) {
                entries.forEach { entry ->
                    DropdownMenuItem(
                        text = { Text(entry.label, style = type.bodyMedium, color = colors.text) },
                        onClick = { menu = false; entry.run() },
                        modifier = Modifier.testTag(entry.tag),
                    )
                }
            }
            val total = "${LoggerChannels.grouped(all.size)} ${if (all.size == 1) "variable" else "variables"}"
            Text(
                "$total · ${LoggerChannels.grouped(selectedNames.size)} logged",
                style = type.bodyMedium, color = colors.text2, modifier = Modifier.weight(1f).testTag("logger-variables-count"),
            )
            TqSearchField(query, { query = it }, Modifier.width(260.dp).testTag("logger-variables-filter"), placeholder = "Filter variables")
        }

        Plate(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                StepSelectionButton(stepVariables, onApplySteps)
                TqOutlineButton("Clear all", { onSelectionChange(emptySet()) }, Modifier.testTag("logger-clear-all"), size = TqButtonSize.SMALL)
                TqOutlineButton(
                    "Save .cfg",
                    onClick = {
                        fileChooser.save("Save .cfg File", File(ecuFilePath).nameWithoutExtension + "_custom.cfg")
                            ?.let { onSaveAsCfg(it, selectedNames.toList()) }
                    },
                    modifier = Modifier.testTag("logger-save-cfg"),
                    enabled = selectedNames.isNotEmpty(),
                    size = TqButtonSize.SMALL,
                )
            }
            StepMissingChannels(stepVariables.missing)
            Row {
                TqTableHeaderCell("", Modifier.width(CHECK_WIDTH))
                TqTableHeaderCell("Name", Modifier.weight(1.5f))
                TqTableHeaderCell("Alias", Modifier.weight(2f))
                TqTableHeaderCell("Address", Modifier.weight(1f))
                TqTableHeaderCell("Size", Modifier.weight(0.6f))
                TqTableHeaderCell("Unit", Modifier.weight(0.8f))
                TqTableHeaderCell("Description", Modifier.weight(3f))
            }
            TqTableRowDivider()
            ScrollingRows(shown, key = { it.name }) { entry ->
                VariableRow(
                    name = entry.name,
                    checked = entry.name in selectedNames,
                    onChecked = { on -> onSelectionChange(if (on) selectedNames + entry.name else selectedNames - entry.name) },
                ) {
                    TqTableCell(entry.name, Modifier.weight(1.5f))
                    TqTableCell(entry.alias, Modifier.weight(2f))
                    TqTableCell("0x${"%06X".format(Locale.ROOT, entry.address)}", Modifier.weight(1f))
                    TqTableCell("${entry.size}", Modifier.weight(0.6f))
                    TqTableCell(entry.unit, Modifier.weight(0.8f))
                    TqTableCell(entry.comment, Modifier.weight(3f))
                }
            }
        }
    }
}

private class EcuEntryAction(val label: String, val tag: String, val run: () -> Unit)

private fun List<StandardUdsDid>.matchingStandardDids(query: String): List<StandardUdsDid> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return this
    val q = trimmed.lowercase(Locale.ROOT)
    val hexQuery = q.removePrefix("0x")
    return filter { spec ->
        val didHex = "%04x".format(Locale.ROOT, spec.did)
        spec.name.lowercase(Locale.ROOT).contains(q) ||
            spec.alias.lowercase(Locale.ROOT).contains(q) ||
            spec.unit.lowercase(Locale.ROOT).contains(q) ||
            "0x$didHex".contains(q) ||
            (hexQuery.isNotEmpty() && didHex.contains(hexQuery))
    }
}

private fun List<EcuEntry>.matching(query: String): List<EcuEntry> {
    if (query.isBlank()) return this
    val q = query.lowercase()
    return filter {
        it.name.lowercase().contains(q) || it.alias.lowercase().contains(q) ||
            it.comment.lowercase().contains(q) || it.unit.lowercase().contains(q)
    }
}

private val CHECK_WIDTH = 48.dp

@Composable
private fun <T> androidx.compose.foundation.layout.ColumnScope.ScrollingRows(items: List<T>, key: (T) -> Any, row: @Composable (T) -> Unit) {
    Box(Modifier.weight(1f)) {
        val listState = rememberLazyListState()
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("logger-variable-rows")) {
            items(items, key = key) { item ->
                row(item)
                TqTableRowDivider()
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

/** The whole row toggles the variable, so the keyboard reaches each one once. */
@Composable
private fun VariableRow(name: String, checked: Boolean, onChecked: (Boolean) -> Unit, cells: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChecked)
            .testTag("logger-variable-$name"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(CHECK_WIDTH), contentAlignment = Alignment.Center) {
            Checkbox(checked = checked, onCheckedChange = null)
        }
        cells()
    }
}

@Composable
private fun StepSelectionButton(steps: LoggerStepVariables, onApply: () -> Unit) {
    TqOutlineButton(
        "Select step channels", onApply, modifier = Modifier.testTag("logger-select-step-channels"),
        enabled = steps.selected.isNotEmpty(), size = TqButtonSize.SMALL,
    )
}

@Composable
private fun StepMissingChannels(missing: List<Pair<String, String>>) {
    if (missing.isEmpty()) return
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 104.dp).testTag("logger-missing-step-channels")) {
        items(missing) { (step, channel) ->
            Text("$step · no $channel", style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
        }
    }
}
