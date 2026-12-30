package ui.screens.plsol

import ui.components.LabelledCheckbox
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.boostrequest.CeilingProposal
import domain.model.boostrequest.CurveProposal
import domain.model.boostrequest.Ds1Lift
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.Resolved
import domain.model.boostrequest.valueOrNull
import ui.components.MapCellCommit
import ui.components.MapTable
import ui.components.TypedCellActions
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqPillField
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.theme.TqTheme
import java.util.Locale

private fun format(value: Double, decimals: Int): String =
    if (value.isFinite()) String.format(Locale.ROOT, "%.${decimals}f", value) else "—"

private fun boostText(gaugeMbar: Double, showMbar: Boolean): String =
    if (showMbar) format(gaugeMbar, 0) else format(gaugeMbar * PSI_PER_MBAR, 1)

private fun rpmHeaders(rpm: List<Double>) = rpm.map { format(it, 0) }

/** How much was typed into a table, and its Reset once anything was. */
@Composable
private fun Typed(count: Int, tag: String, onReset: () -> Unit) {
    if (count > 0) TypedCellActions(count, tag, onReset)
}

@Composable
private fun RequestPlate(title: String, typed: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Kicker(title, modifier = Modifier.weight(1f))
            typed()
        }
        content()
    }
}

/** A map the page cannot show. */
@Composable
private fun Missing(text: String) {
    Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
}

// ── ME7 / MED9 ────────────────────────────────────────────────────────────

/** An editable curve over engine speed: a one-row table under its name. */
@Composable
private fun CurveTable(
    label: String,
    rpm: List<Double>,
    values: List<Double>,
    changed: Set<Int>,
    typed: Set<Double>,
    tag: String,
    onCommitted: (List<MapCellCommit>) -> Unit,
) {
    Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    MapTable(
        map = Map3d(rpm.toTypedArray(), emptyArray(), arrayOf(values.toTypedArray())),
        // Room for the table's error line under its one row.
        modifier = Modifier.heightIn(min = 56.dp),
        onCellsCommitted = onCommitted,
        testTagPrefix = tag,
        decimals = 1,
        ringed = { _, c -> c in changed },
        typed = { _, c -> rpm.getOrNull(c) in typed },
    )
}

/**
 * Tables and rows over one engine speed axis: they share their columns, a map table's, and so one sideways scroll.
 * Each table then has its full width and never scrolls by itself.
 */
@Composable
private fun RpmColumns(columns: Int, tag: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.testTag("$tag-scroll").horizontalScroll(rememberScrollState())) {
        Column(Modifier.width(HEADER_WIDTH + CELL_WIDTH * columns), content = content)
    }
}

/** What is only read over engine speed: a name, the text of each column and the tag its cells carry. */
private data class ReadRow(val label: String, val cells: List<String>, val tag: String)

/** Each row under its name, a cell under the table cell it is compared with. */
@Composable
private fun ReadRows(rows: List<ReadRow>) {
    rows.forEach { row ->
        TqTableRowDivider(Modifier.padding(top = 4.dp))
        Text(row.label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
        Row(Modifier.padding(start = HEADER_WIDTH)) {
            row.cells.forEachIndexed { c, text ->
                // A map table's own cell text; TqTableCell's padding would leave a number no room in this width.
                Text(
                    text,
                    modifier = Modifier.width(CELL_WIDTH).testTag("${row.tag}-$c"),
                    style = TqTheme.typography.monoNumbers,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    color = TqTheme.colors.text,
                )
            }
        }
    }
}

/**
 * Boost and LDRXN over engine speed, both editable, over what the file holds and what the logs reached. They sit
 * under the chart, in its plate.
 */
@Composable
internal fun LoadRequestRows(state: PlsolUiState, write: BoostRequestWrite, vm: PlsolViewModel) {
    val view = write.load ?: return
    val ldrxn = view.proposal.ldrxn ?: return
    val inRev = "In ${write.readLabel}"
    val unit = if (state.showMbar) "mbar" else "psi"
    val rpm = ldrxn.curve.rpm
    TqTableRowDivider(Modifier.padding(vertical = 8.dp))
    // Boost and LDRXN are one curve typed either way, so they count and reset together.
    Typed(view.typed.ldrxn.size, "plsol-ldrxn") { vm.resetRequest(BoostRequestTable.LDRXN) }
    RpmColumns(rpm.size, "plsol-ldrxn") {
        CurveTable(
            "Boost · $unit (Editable)",
            rpm,
            // To the decimals the unit is shown with.
            ldrxn.boostGaugeMbar.map { boostText(it, state.showMbar).toDoubleOrNull() ?: Double.NaN },
            ldrxn.changed,
            view.typed.ldrxn.keys,
            "plsol-boost",
            vm::enterBoost,
        )
        CurveTable(
            "LDRXN · % load (Editable)", rpm, ldrxn.values, ldrxn.changed, view.typed.ldrxn.keys, "plsol-ldrxn",
            vm::enterLoad
        )
        ReadRows(
            listOfNotNull(
                ReadRow("$inRev · % load", ldrxn.curve.values.map { format(it, 1) }, "plsol-ldrxn-inrev"),
                ReadRow(
                    "$inRev · $unit",
                    ldrxn.fileBoostGaugeMbar.map { boostText(it, state.showMbar) },
                    "plsol-boost-inrev"
                ),
                ReadRow(
                    "Most logged · $unit",
                    rpm.indices.map { i -> view.mostLogged[i]?.let { boostText(it, state.showMbar) }.orEmpty() },
                    "plsol-most-logged"
                ).takeIf { view.mostLogged.isNotEmpty() },
            )
        )
    }
}

/** The knock limit and the ceiling, each in a plate of its own. */
@Composable
internal fun LoadRequestPlates(
    state: PlsolUiState,
    write: BoostRequestWrite,
    vm: PlsolViewModel,
) {
    val view = write.load ?: return
    val inRev = "In ${write.readLabel}"
    view.proposal.knock?.let { knock ->
        RequestPlate("Under knock", typed = {
            Typed(view.typed.knock.size, "plsol-ldrxnzk") { vm.resetRequest(BoostRequestTable.KNOCK) }
        }) {
            val rpm = knock.curve.rpm
            RpmColumns(rpm.size, "plsol-ldrxnzk") {
                CurveTable(
                    "LDRXNZK · % load (Editable)", rpm, knock.values, knock.changed, view.typed.knock.keys,
                    "plsol-ldrxnzk", vm::enterKnockLoad
                )
                ReadRows(
                    listOf(ReadRow("$inRev · % load", knock.curve.values.map { format(it, 1) }, "plsol-ldrxnzk-inrev"))
                )
            }
        }
    }
    if (view.proposal.knock == null) {
        val reason = when (val knock = view.file.knock) {
            is Resolved.Absent -> "LDRXNZK is not in this definition"
            is Resolved.Unusable -> knock.reason
            is Resolved.Found -> null
        }
        reason?.let { RequestPlate("Under knock") { Missing(it) } }
    }
    CeilingPlate(view.file.ceiling, view.proposal.ceiling, view.typed.ceiling.keys, inRev, vm)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CeilingPlate(
    ceiling: Resolved<*>,
    proposal: CeilingProposal?,
    typed: Set<Pair<Double, Double>>,
    inRev: String,
    vm: PlsolViewModel,
) {
    val name = proposal?.table?.definition?.tableName ?: "KFLDHBN"
    RequestPlate("Boost ceiling · $name · pressure ratio by rpm and intake °C", typed = {
        Typed(typed.size, "plsol-ceiling") { vm.resetRequest(BoostRequestTable.CEILING) }
    }) {
        if (proposal == null) {
            Missing((ceiling as? Resolved.Unusable)?.reason ?: "KFLDHBN is not in this definition")
            return@RequestPlate
        }
        val table = proposal.table
        fun view(ratios: List<List<Double>>) = Map3d(
            table.rpm.toTypedArray(), table.intakeC.toTypedArray(),
            Array(ratios.size) { ratios[it].toTypedArray() }
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val width = HEADER_WIDTH + CELL_WIDTH * table.rpm.size
            Column(Modifier.width(width)) {
                Text(inRev, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                MapTable(map = view(table.ratios), editable = false, testTagPrefix = "plsol-ceiling-original", decimals = 3)
            }
            Column(Modifier.width(width)) {
                Text("Request (Editable)", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                MapTable(
                    map = view(proposal.ratios),
                    onCellsCommitted = vm::enterCeiling,
                    onMapPasted = { pasted ->
                        if (pasted.xAxis.contentEquals(table.rpm.toTypedArray()) &&
                            pasted.yAxis.contentEquals(table.intakeC.toTypedArray())
                        ) null else "The pasted axes are not KFLDHBN's"
                    },
                    testTagPrefix = "plsol-ceiling",
                    decimals = 3,
                    ringed = { r, c -> (r to c) in proposal.changed },
                    typed = { r, c -> (table.intakeC.getOrNull(r) to table.rpm.getOrNull(c)) in typed },
                )
            }
        }
    }
}

private val HEADER_WIDTH = 54.dp
private val CELL_WIDTH = 58.dp

// ── MED17 ─────────────────────────────────────────────────────────────────

/** The boost limit of one map switch, or of a stock file, and the absolute ceiling over it. */
@Composable
internal fun Ds1RequestPlates(write: BoostRequestWrite, vm: PlsolViewModel) {
    val view = write.ds1 ?: return
    val inRev = "In ${write.readLabel}"
    if (view.file.switches.isEmpty()) return
    if (!view.file.stock) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Kicker("Map switch")
            TqViewPills(
                views = view.file.switches,
                selected = view.mapSwitch,
                onSelect = vm::selectMapSwitch,
                label = { it.toString() },
                optionTag = { "plsol-switch-$it" },
            )
        }
    }
    BoostLimitPlate(view, inRev, vm)
    CeilingPressurePlate(view, inRev, vm)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoostLimitPlate(view: Ds1RequestView, inRev: String, vm: PlsolViewModel) {
    val of = if (view.file.stock) "" else " · map switch ${view.mapSwitch}"
    RequestPlate("Boost limit$of · KFVNTUXS", typed = {
        Typed(view.typedBoost, "plsol-ds1-ratio") { vm.resetRequest(BoostRequestTable.BOOST_LIMIT) }
    }) {
        val shown = view.proposal.fuels.first()
        val table = shown.boost
        if (table == null) {
            Missing(view.file.problem(Ds1LimitFile.BOOST, shown.fuel, view.mapSwitch).orEmpty())
            return@RequestPlate
        }
        val other = view.proposal.fuels.getOrNull(1)?.takeIf { it.boost != null }
        val original = shown.fileMbar.maxOrNull()
        val otherOriginal = other?.fileMbar?.maxOrNull()
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = 8.dp),
        ) {
            Text("Boost", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
            TqPillField(
                value = view.boostText,
                onValueChange = vm::enterBoostFill,
                modifier = Modifier.width(128.dp).testTag("plsol-ds1-boost")
                    .semantics { contentDescription = "Boost, mbar abs" },
            )
            Text("mbar abs", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
            if (original != null) {
                val ethanol = otherOriginal?.takeIf { format(it, 0) != format(original, 0) }
                    ?.let { " · Ethanol ${format(it, 0)}" }.orEmpty()
                Text(
                    "$inRev ${format(original, 0)}$ethanol",
                    style = TqTheme.typography.monoNumbers,
                    color = TqTheme.colors.text2,
                    modifier = Modifier.testTag("plsol-ds1-boost-inrev"),
                )
            }
        }
        fun map(ratios: List<List<Double>>) = Map3d(
            table.ambientMbar.toTypedArray(), table.rpm.toTypedArray(),
            Array(ratios.size) { ratios[it].toTypedArray() }
        )
        // One table stands for both fuels only where they would hold the same.
        val differs = other != null && other.ratios != shown.ratios
        Text(
            "Pressure ratio by rpm and ambient mbar${if (differs) " · ${shown.fuel.label}" else ""} (Editable)",
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.text2,
        )
        MapTable(
            map = map(shown.ratios),
            onCellsCommitted = vm::enterSwitchBoost,
            onMapPasted = { pasted ->
                if (pasted.xAxis.contentEquals(table.ambientMbar.toTypedArray()) &&
                    pasted.yAxis.contentEquals(table.rpm.toTypedArray())
                ) null else "The pasted axes are not this table's"
            },
            ringed = { r, c -> (r to c) in shown.changed },
            typed = { r, c -> (table.rpm.getOrNull(r) to table.ambientMbar.getOrNull(c)) in view.typedCells },
            testTagPrefix = "plsol-ds1-ratio",
            decimals = 3,
        )
        if (differs) {
            val otherTable = other!!.boost!!
            Text(
                "Pressure ratio · ${other.fuel.label}",
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.text2,
                modifier = Modifier.padding(top = 12.dp),
            )
            MapTable(
                map = Map3d(
                    otherTable.ambientMbar.toTypedArray(), otherTable.rpm.toTypedArray(),
                    Array(other.ratios.size) { other.ratios[it].toTypedArray() }
                ),
                editable = false,
                ringed = { r, c -> (r to c) in other.changed },
                testTagPrefix = "plsol-ds1-ratio-ethanol",
                decimals = 3,
            )
        }
    }
}

@Composable
private fun CeilingPressurePlate(view: Ds1RequestView, inRev: String, vm: PlsolViewModel) {
    RequestPlate("Boost ceiling · PVDSRXABS", typed = {
        Typed(view.typedCeiling, "plsol-ds1-ceiling") { vm.resetRequest(BoostRequestTable.CEILING_PRESSURE) }
    }) {
        val ceiling = view.file.ceiling.valueOrNull()
        if (ceiling == null) {
            Missing((view.file.ceiling as? Resolved.Unusable)?.reason ?: "PVDSRXABS is not in this definition")
            return@RequestPlate
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TqPillField(
                value = view.ceilingText,
                onValueChange = vm::enterCeilingPressure,
                modifier = Modifier.width(128.dp).testTag("plsol-ds1-ceiling")
                    .semantics { contentDescription = "PVDSRXABS, mbar abs" },
            )
            Text("mbar abs", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
            Text(
                "$inRev ${format(ceiling.mbar, 0)}",
                style = TqTheme.typography.monoNumbers,
                color = TqTheme.colors.text2,
                modifier = Modifier.testTag("plsol-ds1-ceiling-original"),
            )
        }
    }
}

// ── Write band ────────────────────────────────────────────────────────────

@Composable
internal fun BoostRequestBand(
    state: PlsolUiState,
    write: BoostRequestWrite,
    target: WriteTarget,
    vm: PlsolViewModel,
) {
    val colors = TqTheme.colors
    WriteBand(
        title = vm.bandTitle(write),
        what = vm.writeName(write),
        target = target,
        onWrite = { vm.requestWrite(target) },
        modifier = Modifier.testTag("plsol-write-band"),
        enabled = write.canWrite,
        pending = write.reading,
        alwaysWrite = write.refusal == null && !write.reading,
        reason = write.refusal ?: "Reading the file".takeIf { write.reading },
        values = bandValues(write),
        status = state.writeStatus,
        controls = {
            write.ds1?.takeIf { !it.file.stock && it.file.switches.isNotEmpty() }?.let { view ->
                LabelledCheckbox(
                    "All 10 map switches", view.allSwitches, vm::setAllMapSwitches,
                    Modifier.testTag("plsol-all-switches"),
                )
            }
            if (write.warnings.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    write.warnings.forEach {
                        Text(
                            it,
                            style = TqTheme.typography.bodySmall,
                            color = colors.warn,
                            modifier = Modifier.testTag("plsol-warning"),
                        )
                    }
                }
            }
        },
    )
}

/** The highest boost the limit asks for, and each limit lifted over it, before and after. */
private fun bandValues(write: BoostRequestWrite): List<WriteBandValue> {
    val view = write.ds1 ?: return emptyList()
    fun value(label: String, before: Double?, after: Double?, decimals: Int, unit: String): WriteBandValue? {
        if (before == null || after == null || format(before, decimals) == format(after, decimals)) return null
        return WriteBandValue(label, format(before, decimals), format(after, decimals), unit = unit)
    }
    val shown = view.proposal.fuels.first()
    val of = if (view.file.stock) "" else " · map switch ${view.mapSwitch}"
    return listOfNotNull(
        value("Peak boost$of", shown.fileMbar.maxOrNull(), shown.requestMbar.maxOrNull(), 0, "mbar abs")
    ) + view.proposal.lifts.groupBy { it.name }.flatMap { (name, lifts) ->
        val (decimals, unit) = when (name) {
            "Load limit" -> 0 to "%"
            "Compressor-outlet limit" -> 2 to "ratio"
            else -> 0 to "mbar abs"
        }
        // Tables lifted from and to the same read as one; where they differ each is named with whose it is.
        val alike = lifts.groupBy { format(it.before, decimals) to format(it.after, decimals) }.values
        alike.mapNotNull { same ->
            val label = if (alike.size == 1) name else "$name · ${owners(same, lifts)}"
            value(label, same.first().before, same.first().after, decimals, unit)
        }
    }
}

/** "Ethanol", or with its map switches where the other tables of that fuel are lifted differently: "Ethanol 2, 5". */
private fun owners(these: List<Ds1Lift>, all: List<Ds1Lift>): String =
    these.groupBy { it.fuel }.entries.joinToString(" · ") { (fuel, ofFuel) ->
        val whole = all.count { it.fuel == fuel } == ofFuel.size
        listOfNotNull(fuel?.label, ofFuel.takeUnless { whole }?.mapNotNull { it.mapSwitch }?.joinToString()).joinToString(" ")
    }
