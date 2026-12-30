package ui.screens.sniffer

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.revLabel
import data.sniffer.SniffResult
import di.rememberCarLogLibrary
import domain.port.CarLogLibraryRepository
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqPicker
import ui.components.tq.TqSearchField
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.screens.logger.EcuSaveBar
import ui.screens.logger.Labelled
import ui.screens.logger.LoggerChannels
import ui.screens.logger.LoggerDesk
import ui.screens.logger.SnifferConfidence
import ui.screens.logger.VariablesSubPageHeader
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

/** How faint a row below the chosen confidence is drawn: it is read, but not saved. */
private const val DROPPED_ROW_ALPHA = 0.45f

/**
 * "Find addresses in a BIN": signatures of a reference file and its BIN, searched for in the BIN of one of the car's
 * revisions, saved as an `.ecu` and handed to the Logger. Everything chosen lives in [desk], so it is still there
 * after the page was left. [current], the Logger's `.ecu`, gives the software number and engine of the new one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RamSnifferPage(desk: LoggerDesk, car: Car?, current: EcuFile?, onBack: () -> Unit) {
    val state by desk.snifferWork.collectAsState()
    val progress by desk.snifferProgress.collectAsState()
    val fileChooser = LocalFileChooser.current
    val colors = TqTheme.colors
    val type = TqTheme.typography

    val partNumber = state.partNumber ?: car?.partNumber.orEmpty()
    val swNumber = state.swNumber ?: current?.swNumber.orEmpty()
    val engineId = state.engineId ?: current?.engineId.orEmpty()
    val results = state.results
    val logLibrary = rememberCarLogLibrary()
    val logChanges by logLibrary.changes.collectAsState()
    val logTarget = remember(car, logChanges) {
        car?.let { CarLogLibraryRepository.logTarget(it, logLibrary.listCarCached(it))?.number }
    }
    LaunchedEffect(logTarget) { desk.followCar() }

    Column(Modifier.fillMaxSize().padding(16.dp).testTag("sniffer-page"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        VariablesSubPageHeader("Find addresses in a BIN", onBack)
        Plate(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(12.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Labelled("Reference") {
                    FilePill(state.reference, "sniffer-reference") {
                        fileChooser.open("Select Reference (DAMOS .dam / .ecu / .A2L)")?.let(desk::chooseReference)
                    }
                }
                Labelled("Its BIN") {
                    FilePill(state.referenceBin, "sniffer-reference-bin") {
                        fileChooser.open("Select Reference BIN/HEX")?.let(desk::chooseReferenceBin)
                    }
                }
                Labelled("Target BIN") { TargetPicker(car, state.target, logTarget, desk::chooseTarget) }
            }
            if (state.building || state.scanning) {
                Text(
                    progress.statusMessage.ifEmpty { if (state.building) "Building signatures…" else "Scanning…" },
                    style = type.bodySmall, color = colors.text2, modifier = Modifier.padding(top = 8.dp).testTag("sniffer-progress"),
                )
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.database?.let {
                Text(
                    "${LoggerChannels.grouped(it.signatures.size)} signature sets from ${LoggerChannels.grouped(it.variables.size)} variables",
                    style = type.bodySmall, color = colors.text3, modifier = Modifier.padding(top = 8.dp).testTag("sniffer-built"),
                )
            }
            state.error?.let {
                Text(it, style = type.bodyMedium, color = colors.coral, modifier = Modifier.padding(top = 8.dp).testTag("sniffer-error"))
            }
            if (results == null && !state.building && !state.scanning && state.error == null) {
                Text(
                    "Choose a reference and its BIN to find its variables in the target BIN.",
                    style = type.bodyMedium, color = colors.text3, modifier = Modifier.padding(top = 16.dp).testTag("sniffer-empty"),
                )
            }
            if (results != null) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${LoggerChannels.grouped(results.size)} of ${LoggerChannels.grouped(state.database?.variables?.size ?: 0)} found",
                        style = type.titleMedium, color = colors.text, modifier = Modifier.testTag("sniffer-found"),
                    )
                    Labelled("Confidence") {
                        TqSegmented(
                            options = SnifferConfidence.entries,
                            selected = state.confidence,
                            onSelect = { chosen -> desk.editSniffer { it.copy(confidence = chosen) } },
                            label = { it.label },
                            optionTag = { "sniffer-confidence-${it.tag}" },
                        )
                    }
                    TqSearchField(
                        state.filter, { text -> desk.editSniffer { it.copy(filter = text) } },
                        Modifier.width(260.dp).testTag("sniffer-filter"), placeholder = "Filter variables",
                    )
                }
                ResultTable(results, state.filter, state.confidence, Modifier.weight(1f))
            }
        }
        EcuSaveBar(
            tag = "sniffer",
            count = state.kept.size,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
            onPartNumber = { text -> desk.editSniffer { it.copy(partNumber = text) } },
            onSwNumber = { text -> desk.editSniffer { it.copy(swNumber = text) } },
            onEngineId = { text -> desk.editSniffer { it.copy(engineId = text) } },
            canSave = state.kept.isNotEmpty() && !state.saving,
            onSave = {
                val name = if (swNumber.isNotBlank()) "SNIFF_$swNumber.ecu" else "sniffed.ecu"
                fileChooser.save("Save .ecu File", name)?.let { desk.saveSniffed(it, partNumber, swNumber, engineId) }
            },
        )
    }
}

/** A pill naming the chosen file; pressing it opens the file dialog. */
@Composable
private fun FilePill(file: File?, tag: String, onChoose: () -> Unit) {
    TqPicker(
        value = file?.name ?: "Choose…",
        expanded = false,
        onExpandedChange = { onChoose() },
        modifier = Modifier.testTag(tag),
    ) {}
}

/** The car's revisions, newest first; the one logs go to is scanned unless another is chosen. */
@Composable
private fun TargetPicker(car: Car?, target: Int?, suggested: Int?, onChoose: (Int) -> Unit) {
    val revisions = car?.revisions.orEmpty().sortedByDescending { it.number }
    fun name(number: Int): String {
        val revision = revisions.firstOrNull { it.number == number } ?: return revLabel(number)
        val file = File(revision.sourceFileName).nameWithoutExtension
        // A finished draft's BIN is named after its own number, which the label already says.
        return "${revLabel(number)} · ${if (file == "R$number") revision.name else file}"
    }
    val chosen = target ?: suggested
    TqPicker<Int?>(
        options = revisions.map { it.number },
        selected = chosen,
        onSelect = { number -> number?.let(onChoose) },
        modifier = Modifier.testTag("sniffer-target"),
        label = { number ->
            when {
                revisions.isEmpty() -> "No BIN in this car"
                number == null -> "Choose a revision"
                else -> name(number)
            }
        },
        enabled = revisions.isNotEmpty(),
        optionTag = { "sniffer-target-$it" },
    )
}

@Composable
private fun ResultTable(results: List<SniffResult>, filter: String, confidence: SnifferConfidence, modifier: Modifier) {
    val shown = remember(results, filter) {
        if (filter.isBlank()) results else results.filter { it.variableName.lowercase().contains(filter.lowercase()) }
    }
    Column(modifier) {
        Row {
            TqTableHeaderCell("Name", Modifier.weight(2f))
            TqTableHeaderCell("Address", Modifier.weight(1.2f))
            TqTableHeaderCell("Confidence", Modifier.weight(1.2f))
            TqTableHeaderCell("Matches", Modifier.weight(0.8f))
            TqTableHeaderCell("Agree", Modifier.weight(0.8f))
        }
        TqTableRowDivider()
        Box(Modifier.weight(1f)) {
            val listState = rememberLazyListState()
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(shown, key = { it.variableName }) { result ->
                    val dropped = result.confidence < confidence.threshold
                    Row(
                        Modifier.fillMaxWidth()
                            .alpha(if (dropped) DROPPED_ROW_ALPHA else 1f)
                            .then(if (dropped) Modifier.semantics { stateDescription = "Below ${confidence.label}, not saved" } else Modifier)
                            .testTag("sniffer-row-${result.variableName}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TqTableCell(result.variableName, Modifier.weight(2f))
                        TqTableCell("0x${"%06X".format(Locale.ROOT, result.discoveredAddress)}", Modifier.weight(1.2f))
                        Row(Modifier.weight(1.2f), verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(
                                when {
                                    result.confidence >= SnifferConfidence.OVER_90.threshold -> StatusKind.Ok
                                    result.confidence >= SnifferConfidence.OVER_60.threshold -> StatusKind.Warn
                                    else -> StatusKind.Bad
                                },
                            )
                            TqTableCell("%.1f %%".format(Locale.ROOT, result.confidence * 100))
                        }
                        TqTableCell("${result.matchCount}", Modifier.weight(0.8f))
                        TqTableCell("${result.agreementCount}", Modifier.weight(0.8f))
                    }
                    TqTableRowDivider()
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}
