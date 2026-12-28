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
import domain.model.boostrequest.Ds1Fuel
import domain.model.boostrequest.Ds1FuelView
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.Resolved
import domain.model.boostrequest.valueOrNull
import ui.components.MapCellCommit
import ui.components.MapTable
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqLink
import ui.components.tq.TqPillField
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

private fun format(value: Double, decimals: Int): String =
    if (value.isFinite()) String.format(Locale.ROOT, "%.${decimals}f", value) else "—"

private fun boostText(gaugeMbar: Double, showMbar: Boolean): String =
    if (showMbar) format(gaugeMbar, 0) else format(gaugeMbar * PSI_PER_MBAR, 1)

private fun rpmHeaders(rpm: List<Double>) = rpm.map { format(it, 0) }

@Composable
private fun RequestPlate(title: String, content: @Composable () -> Unit) {
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Kicker(title, modifier = Modifier.padding(bottom = 8.dp))
        content()
    }
}

/** A map the page cannot show, and the way to Setup. */
@Composable
private fun Missing(text: String, onOpenSetup: () -> Unit) {
    Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    TqLink("Open Setup", onOpenSetup, modifier = Modifier.testTag("plsol-plate-open-setup"))
}

// ── ME7 / MED9 ────────────────────────────────────────────────────────────

/** An editable curve over engine speed: a one-row table under its name. */
@Composable
private fun CurveTable(
    label: String,
    rpm: List<Double>,
    values: List<Double>,
    changed: Set<Int>,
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
    RpmColumns(rpm.size, "plsol-ldrxn") {
        CurveTable(
            "Boost · $unit (Editable)",
            rpm,
            // To the decimals the unit is shown with.
            ldrxn.boostGaugeMbar.map { boostText(it, state.showMbar).toDoubleOrNull() ?: Double.NaN },
            ldrxn.changed,
            "plsol-boost",
            vm::enterBoost,
        )
        CurveTable("LDRXN · % load (Editable)", rpm, ldrxn.values, ldrxn.changed, "plsol-ldrxn", vm::enterLoad)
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
    onOpenSetup: () -> Unit,
) {
    val view = write.load ?: return
    val inRev = "In ${write.readLabel}"
    view.proposal.knock?.let { knock ->
        RequestPlate("Under knock") {
            val rpm = knock.curve.rpm
            RpmColumns(rpm.size, "plsol-ldrxnzk") {
                CurveTable(
                    "LDRXNZK · % load (Editable)", rpm, knock.values, knock.changed, "plsol-ldrxnzk",
                    vm::enterKnockLoad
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
        reason?.let { RequestPlate("Under knock") { Missing(it, onOpenSetup) } }
    }
    CeilingPlate(view.file.ceiling, view.proposal.ceiling, inRev, vm, onOpenSetup)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CeilingPlate(
    ceiling: Resolved<*>,
    proposal: CeilingProposal?,
    inRev: String,
    vm: PlsolViewModel,
    onOpenSetup: () -> Unit,
) {
    val name = proposal?.table?.definition?.tableName ?: "KFLDHBN"
    RequestPlate("Boost ceiling · $name · pressure ratio by rpm and intake °C") {
        if (proposal == null) {
            Missing((ceiling as? Resolved.Unusable)?.reason ?: "KFLDHBN is not in this definition", onOpenSetup)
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
                )
            }
        }
    }
}

private val HEADER_WIDTH = 54.dp
private val CELL_WIDTH = 58.dp

// ── DS1 ───────────────────────────────────────────────────────────────────

/** The boost and load limits of one map switch, and the absolute ceiling over all of them. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Ds1RequestPlates(write: BoostRequestWrite, vm: PlsolViewModel, onOpenSetup: () -> Unit) {
    val view = write.ds1 ?: return
    val inRev = "In ${write.readLabel}"
    if (view.file.switches.isEmpty()) return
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
    val gasoline = view.proposal.fuels.first { it.fuel == Ds1Fuel.GASOLINE }
    val ethanol = view.proposal.fuels.first { it.fuel == Ds1Fuel.ETHANOL }
    BoostLimitPlate(view, gasoline, ethanol, inRev, vm, onOpenSetup)
    LoadLimitPlate(view, gasoline, ethanol, inRev, vm, onOpenSetup)
    CeilingPressurePlate(view, inRev, vm, onOpenSetup)
}

@Composable
private fun BoostLimitPlate(
    view: Ds1RequestView,
    gasoline: Ds1FuelView,
    ethanol: Ds1FuelView,
    inRev: String,
    vm: PlsolViewModel,
    onOpenSetup: () -> Unit,
) {
    RequestPlate("Boost limit · map switch ${view.mapSwitch} · KFVNTUXS") {
        val table = gasoline.boost
        if (table == null) {
            Missing(view.file.problem(Ds1LimitFile.BOOST, Ds1Fuel.GASOLINE, view.mapSwitch).orEmpty(), onOpenSetup)
            return@RequestPlate
        }
        val fuelsDiffer = ethanol.boost != null &&
            gasoline.fileMbar.zip(ethanol.fileMbar).any { (a, b) -> abs(a - b) >= 0.5 }
        val request = gasoline.requestMbar
        val loads = request.map { view.conditions.loadAt(it) }
        val suffix = if (fuelsDiffer) " · Gasoline" else ""
        RpmColumns(table.rpm.size, "plsol-ds1-boost") {
            CurveTable(
                "Boost · mbar abs (Editable)",
                table.rpm,
                request.map { Math.round(it).toDouble() },
                view.proposal.changedBoostRows,
                "plsol-ds1-boost",
                vm::enterSwitchBoost,
            )
            ReadRows(
                listOfNotNull(
                    ReadRow("Pressure ratio", view.proposal.ratios.map { format(it, 2) }, "plsol-ds1-ratio"),
                    ReadRow("Load · %", loads.map { format(it ?: Double.NaN, 0) }, "plsol-ds1-boost-load")
                        .takeIf { loads.all { it != null } },
                    ReadRow("$inRev$suffix", gasoline.fileMbar.map { format(it, 0) }, "plsol-ds1-boost-inrev"),
                    ReadRow("$inRev · Ethanol", ethanol.fileMbar.map { format(it, 0) }, "plsol-ds1-boost-inrev-ethanol")
                        .takeIf { fuelsDiffer },
                )
            )
        }
        // Where a row is not one ratio over ambient pressure, a write flattens it: show all of it.
        val same = ethanol.boost?.ratios == table.ratios
        val uneven = listOfNotNull(gasoline, ethanol.takeUnless { same }).filter { fuel ->
            fuel.boost?.ratios?.any { row -> row.max() - row.min() > 1e-3 } == true
        }
        uneven.forEach { fuel ->
            val boost = fuel.boost!!
            val of = if (same) "" else " · ${fuel.fuel.label}"
            Text(
                "$inRev$of · pressure ratio over ambient mbar and rpm",
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.text2,
                modifier = Modifier.padding(top = 12.dp),
            )
            MapTable(
                map = Map3d(
                    boost.ambientMbar.toTypedArray(), boost.rpm.toTypedArray(),
                    Array(boost.ratios.size) { boost.ratios[it].toTypedArray() }
                ),
                editable = false,
                testTagPrefix = "plsol-ds1-ratio-${fuel.fuel.name.lowercase(Locale.ROOT)}",
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LoadLimitPlate(
    view: Ds1RequestView,
    gasoline: Ds1FuelView,
    ethanol: Ds1FuelView,
    inRev: String,
    vm: PlsolViewModel,
    onOpenSetup: () -> Unit,
) {
    RequestPlate("Load limit · % · map switch ${view.mapSwitch} · KFRLXTSRN") {
        val table = gasoline.load
        if (table == null) {
            Missing(view.file.problem(Ds1LimitFile.LOAD, Ds1Fuel.GASOLINE, view.mapSwitch).orEmpty(), onOpenSetup)
            return@RequestPlate
        }
        val other = ethanol.load
        val originalsDiffer = other != null && other.loads != table.loads
        // Each fuel marks its own capping cells, so one table stands for both only where those agree too.
        val proposalsDiffer = other != null &&
            (ethanol.loads != gasoline.loads || ethanol.cappingLoads != gasoline.cappingLoads)
        fun map(loads: List<List<Double>>) = Map3d(
            table.rpm.toTypedArray(), table.intakeC.toTypedArray(),
            Array(loads.size) { loads[it].toTypedArray() }
        )
        val width = HEADER_WIDTH + CELL_WIDTH * table.rpm.size
        val capped = TqTheme.colors.warnFill
        @Composable
        fun titled(title: String, content: @Composable () -> Unit) = Column(Modifier.width(width)) {
            Text(title, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
            content()
        }
        @Composable
        fun proposed(fuel: Ds1FuelView, tag: String, editable: Boolean) = MapTable(
            map = map(fuel.loads),
            editable = editable,
            onCellsCommitted = if (editable) vm::enterSwitchLoad else null,
            onMapPasted = if (!editable) null else { pasted ->
                if (pasted.xAxis.contentEquals(table.rpm.toTypedArray()) &&
                    pasted.yAxis.contentEquals(table.intakeC.toTypedArray())
                ) null else "The pasted axes are not this table's"
            },
            cellColorProvider = { r, c -> capped.takeIf { (r to c) in fuel.cappingLoads } },
            ringed = { r, c -> (r to c) in fuel.changedLoads },
            testTagPrefix = tag,
        )
        @Composable
        fun original(loads: List<List<Double>>, tag: String) =
            MapTable(map = map(loads), editable = false, testTagPrefix = tag)

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            titled(if (proposalsDiffer) "Gasoline (Editable)" else "Request (Editable)") {
                proposed(gasoline, "plsol-ds1-load", editable = true)
            }
            if (proposalsDiffer) titled("Ethanol") { proposed(ethanol, "plsol-ds1-load-ethanol", editable = false) }
            titled(if (originalsDiffer) "$inRev · Gasoline" else inRev) {
                original(table.loads, "plsol-ds1-load-original")
            }
            if (originalsDiffer) titled("$inRev · Ethanol") {
                original(other!!.loads, "plsol-ds1-load-original-ethanol")
            }
        }
    }
}

@Composable
private fun CeilingPressurePlate(
    view: Ds1RequestView,
    inRev: String,
    vm: PlsolViewModel,
    onOpenSetup: () -> Unit,
) {
    RequestPlate("Boost ceiling · PVDSRXABS") {
        val ceiling = view.file.ceiling.valueOrNull()
        if (ceiling == null) {
            Missing(
                (view.file.ceiling as? Resolved.Unusable)?.reason ?: "PVDSRXABS is not in this definition",
                onOpenSetup,
            )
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
    onOpenSetup: () -> Unit,
    onOpenPressureSensors: (() -> Unit)?,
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
            write.ds1?.takeIf { it.file.switches.isNotEmpty() }?.let { view ->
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
            if (write.pastSensors && onOpenPressureSensors != null) {
                TqLink(
                    "Pressure Sensors", onOpenPressureSensors,
                    modifier = Modifier.testTag("plsol-open-pressure-sensors"),
                )
            }
            if (write.writes.isNotEmpty() || write.refusal != null) {
                TqLink("Reset", vm::resetRequest, modifier = Modifier.testTag("plsol-reset"))
            }
            if (write.refusal?.endsWith("is not in this definition") == true) {
                TqLink("Open Setup", onOpenSetup, modifier = Modifier.testTag("plsol-open-setup"))
            }
        },
    )
}

/** The highest boost the map switch asks for and the ceiling over it, where either changes. */
private fun bandValues(write: BoostRequestWrite): List<WriteBandValue> {
    val view = write.ds1 ?: return emptyList()
    fun value(label: String, before: Double?, after: Double?): WriteBandValue? {
        if (before == null || after == null || format(before, 0) == format(after, 0)) return null
        return WriteBandValue(label = label, before = format(before, 0), after = format(after, 0), unit = "mbar abs")
    }
    val gasoline = view.proposal.fuels.first { it.fuel == Ds1Fuel.GASOLINE }
    return listOfNotNull(
        value(
            "Peak boost · map switch ${view.mapSwitch}",
            gasoline.fileMbar.maxOrNull(), gasoline.requestMbar.maxOrNull()
        ),
        value(Ds1LimitFile.CEILING, view.file.ceiling.valueOrNull()?.mbar, view.proposal.ceilingMbar),
    )
}
