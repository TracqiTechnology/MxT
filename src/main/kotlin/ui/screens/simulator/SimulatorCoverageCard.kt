package ui.screens.simulator

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.coverage.SimulatorCoverage
import domain.model.simulator.plant.BinComparisonResult
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.TqChip
import ui.components.tq.TqLink
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import java.util.Locale

/** The figures either BIN's pull rests on a default for. */
internal fun BinComparisonResult.defaultedFigures(): Set<SimulatedFigure> =
    baseCoverage.defaultedFigures() + candidateCoverage.defaultedFigures()

/** "default" beside a title when any of [figures] is in [defaulted]; the tag names the first of them, the title's own. */
@Composable
internal fun DefaultMark(defaulted: Set<SimulatedFigure>, vararg figures: SimulatedFigure) {
    if (figures.any { it in defaulted }) {
        TqChip("default", ChipKind.Warn, Modifier.testTag("sim-default-mark-${figures.first()}"), small = true)
    }
}

/** How much of what the simulated ECU reads came from each BIN, and the list of it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SimulatorCoverageCard(cmp: BinComparisonResult) {
    val c = projectColors()
    var listed by rememberSaveable { mutableStateOf(false) }
    Surface(
        color = c.plate,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-coverage")
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Kicker("SIMULATOR INPUTS")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CoverageCounts("Base", cmp.baseCoverage, "sim-coverage-base", Modifier.align(Alignment.CenterVertically))
                CoverageCounts("Candidate", cmp.candidateCoverage, "sim-coverage-candidate", Modifier.align(Alignment.CenterVertically))
                TqLink(
                    if (listed) "Hide list" else "Show list",
                    onClick = { listed = !listed },
                    modifier = Modifier.align(Alignment.CenterVertically).testTag("sim-coverage-toggle")
                )
            }
            if (listed) CoverageList(cmp.baseCoverage, cmp.candidateCoverage)
        }
    }
}

@Composable
private fun CoverageCounts(label: String, coverage: SimulatorCoverage, tag: String, modifier: Modifier) {
    Text(
        "$label: ${coverage.read} from the BIN · ${coverage.defaulted} defaulted · ${coverage.notModelled} not modelled",
        style = ProjectType.mono(),
        color = projectColors().text2,
        modifier = modifier.testTag(tag)
    )
}

@Composable
private fun CoverageList(base: SimulatorCoverage, candidate: SimulatorCoverage) {
    val baseByName = base.entries.associate { it.name to it.source }
    val candidateByName = candidate.entries.associate { it.name to it.source }
    Column(Modifier.fillMaxWidth().testTag("sim-coverage-list")) {
        CoverageRow(Modifier) {
            TqTableHeaderCell("Input", Modifier.weight(NAME_WEIGHT))
            TqTableHeaderCell("Base", Modifier.weight(SOURCE_WEIGHT))
            TqTableHeaderCell("Candidate", Modifier.weight(SOURCE_WEIGHT))
        }
        for (name in (base.entries + candidate.entries).map { it.name }.distinct()) {
            TqTableRowDivider()
            CoverageRow(Modifier.testTag("sim-coverage-row-$name")) {
                TqTableCell(name, Modifier.weight(NAME_WEIGHT))
                TqTableCell(describe(baseByName[name]), Modifier.weight(SOURCE_WEIGHT))
                TqTableCell(describe(candidateByName[name]), Modifier.weight(SOURCE_WEIGHT))
            }
        }
    }
}

@Composable
private fun CoverageRow(modifier: Modifier, cells: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, content = cells)
}

private const val NAME_WEIGHT = 1f
private const val SOURCE_WEIGHT = 1.6f

/** Where one input came from: the BIN's definition and address, the default used, or "Not modelled". */
internal fun describe(source: CoverageSource?): String = when (source) {
    null -> "—"
    is CoverageSource.FromBin -> listOfNotNull(
        source.definitionName,
        source.address?.let { String.format(Locale.ROOT, "0x%X", it) },
        source.note
    ).joinToString(" · ")
    is CoverageSource.Defaulted -> listOfNotNull("Default ${source.value}", source.reason).joinToString(" · ")
    is CoverageSource.NotModelled -> listOfNotNull("Not modelled", source.note).joinToString(" · ")
}
