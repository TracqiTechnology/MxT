package ui.screens.intaketemp

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberIntakeTempViewModel
import domain.math.map.Map3d
import domain.model.intaketemp.ColdLimit
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.LoadTables
import domain.model.intaketemp.ProposedTable
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.MapTable
import ui.components.PrerequisiteRow
import ui.components.SettingsAndComparison
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.sampleCountColorProvider
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

private const val HPA_TO_PSI = 0.0145038
private const val SEA_LEVEL_HPA = 1013.0
private val RPM_COLUMN: Dp = 64.dp
private val VALUE_COLUMN: Dp = 150.dp
private val LIMIT_COLUMN: Dp = 150.dp

/** The views: the load, one per map, and what holds the load. */
private val VIEWS = listOf("Load") + IntakeTempMap.entries.map { it.name } + "Limits"

private fun fmt(decimals: Int, value: Double): String = String.format(Locale.ROOT, "%.${decimals}f", value)
private fun degrees(c: Double): String = "${fmt(0, c)} °C (${fmt(0, c * 9 / 5 + 32)} °F)"
private fun request(loadPct: Double, pressure: Double): String = "${fmt(0, loadPct)} %  ${fmt(1, (pressure - SEA_LEVEL_HPA) * HPA_TO_PSI)} psi"

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * Load and boost by intake temperature, worked like LDRPID: logs in, the load to ask for in a table to edit, the maps that
 * ask for it, and a write for each.
 */
@Composable
fun IntakeTempScreen(viewModel: IntakeTempViewModel? = null) {
    val vm = viewModel ?: rememberIntakeTempViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.INTAKE_TEMP)

    LaunchedEffect(vm, toolLogs?.signature) { vm.onToolLogsChanged(toolLogs?.files.orEmpty()) }
    for (map in IntakeTempMap.entries) {
        val outcome = state.outcomes[map]
        LaunchedEffect(map, outcome) {
            if (outcome is BinWriteOutcome.Success) {
                delay(3000)
                vm.clearSuccessOutcome(map)
            }
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = { TextButton(onClick = { vm.confirmWrite() }, modifier = Modifier.testTag("write-confirm-yes")) { Text("Yes") } },
            dismissButton = { TextButton(onClick = { vm.dismissWrite() }) { Text("No") } }
        )
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        state.refusal?.let { reason ->
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                Text(
                    reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp).testTag("iat-note")
                )
            }
        }
        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            minComparisonHeight = 340.dp,
            settings = { ConfigCard(state, onPeakLoad = vm::updatePeakLoad) { toolLogs?.let { ToolLogsBar(logs = it) } } },
            comparison = {
                Column(Modifier.fillMaxSize()) {
                    TqSegmented(
                        options = VIEWS.indices.toList(),
                        selected = state.selectedView,
                        onSelect = vm::selectView,
                        label = { VIEWS[it] },
                        optionTag = { "iat-view-$it" },
                        modifier = Modifier.testTag("iat-views")
                    )
                    val view = Modifier.fillMaxWidth().weight(1f)
                    val result = state.result
                    when {
                        result == null -> Empty(state, view)
                        state.selectedView == 0 -> LoadView(result, state.target, state.edits.size, vm::editTarget, vm::resetEdits, view)
                        state.selectedView == VIEWS.lastIndex -> LimitsView(result, view)
                        else -> IntakeTempMap.entries[state.selectedView - 1].let { MapView(it, it.of(result), state.refusal, view) }
                    }
                }
            }
        )
        WriteSection(state, writeTarget) { vm.requestWrite(it, writeTarget) }
    }
}

// ── Configuration ─────────────────────────────────────────────────────

@Composable
private fun ConfigCard(state: IntakeTempUiState, onPeakLoad: (String) -> Unit, logLine: @Composable () -> Unit) {
    var showOptions by remember { mutableStateOf(false) }
    val tq = TqTheme.colors
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Intake Temp", style = TqTheme.typography.headlineLarge, color = tq.text, modifier = Modifier.testTag("iat-title"))
                Text(
                    "Load and boost by intake temperature: the boost of mild air in the cold, with the load denser air adds, up to what each engine speed can use.",
                    style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.padding(bottom = 12.dp)
                )
            }
            TqOutlineButton(if (showOptions) "Hide options" else "Options", onClick = { showOptions = !showOptions }, modifier = Modifier.testTag("iat-options-toggle"))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (maps in IntakeTempMap.entries.chunked(2)) Column(Modifier.weight(1f)) {
                for (map in maps) {
                    val name = map.of(state.tables)?.tableName
                    val refused = map == IntakeTempMap.KFTARX && state.refusal != null
                    val missing = if (state.tables == null) "Not loaded" else "Not in this definition"
                    PrerequisiteRow(map.name, if (refused) "Wrong axis" else name ?: missing, met = name != null && !refused)
                }
            }
            Column(Modifier.weight(2f), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                logLine()
                state.result?.takeIf { it.kftarx != null }?.let {
                    Text(
                        "Peak load ${fmt(1, it.peakLoadPct)} %" + if (state.peakLoadText.isBlank()) ", LDRXN's own" else "",
                        style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.testTag("iat-peak-in-use")
                    )
                }
                if (state.isAnalyzing) LinearProgressIndicator(Modifier.width(200.dp).testTag("iat-progress"))
            }
        }
        if (showOptions || !state.validPeakLoad) OutlinedTextField(
            value = state.peakLoadText,
            onValueChange = onPeakLoad,
            label = { Text("Peak load (%)") },
            placeholder = { Text("LDRXN's own") },
            supportingText = { Text(if (state.validPeakLoad) "Cold air adds no load above this. Empty: LDRXN's own peak." else "Enter a load from 50 to 480 %.") },
            isError = !state.validPeakLoad,
            singleLine = true,
            modifier = Modifier.padding(top = 8.dp).width(320.dp).testTag("iat-peak")
        )
        if (state.refusal == null) for (note in state.result?.notes.orEmpty()) Text(note, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.padding(top = 4.dp).testTag("iat-note"))
        state.failure?.let { Text("The load could not be worked out: $it", style = TqTheme.typography.bodySmall, color = tq.bad, modifier = Modifier.padding(top = 4.dp).testTag("iat-failure")) }
    }
}

// ── Views ─────────────────────────────────────────────────────────────

@Composable
private fun Empty(state: IntakeTempUiState, modifier: Modifier) = Box(modifier, contentAlignment = Alignment.Center) {
    if (state.failure == null && !state.isAnalyzing) {
        Text("Open a BIN with its definition to see its load by intake temperature.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
    }
}

/** What the logs made beside what to ask for. */
@Composable
private fun LoadView(
    result: IntakeTempResult, target: Map3d?, edits: Int, onEdited: (Map3d) -> Unit, onReset: () -> Unit, modifier: Modifier
) {
    val loads = result.loads
    if (loads == null || target == null) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("There is no load to ask for: see the note above.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2) }
        return
    }
    val tq = TqTheme.colors
    val over = loads.overLimit.mapTo(mutableSetOf()) { target.yAxis.indexOf(it.cell.rpm) to target.xAxis.indexOf(it.cell.iatC) }
    Column(modifier.verticalScroll(rememberScrollState())) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                TableHeading("Logged load (%)", "Full pedal, median by rpm and intake temperature in °C")
                if (loads.samples.any { row -> row.any { it > 0 } }) MapTable(
                    map = loads.logged, editable = false, testTagPrefix = "iat-logged", decimals = 1,
                    cellColorProvider = sampleCountColorProvider(loads.samples, tq)
                ) else Column(
                    Modifier.fillMaxWidth().padding(vertical = 48.dp).testTag("iat-logged-none"), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("No full-pedal load logged", style = MaterialTheme.typography.titleSmall)
                    Text("Import full-pedal logs above to see the load the engine made.", style = TqTheme.typography.bodySmall, color = tq.text2)
                }
            }
            Column(Modifier.weight(1f)) {
                Row {
                    Column(Modifier.weight(1f)) { TableHeading("Load to ask for (%, editable)", "From the model, the logs and each speed's limit") }
                    if (edits > 0) TextButton(onClick = onReset, modifier = Modifier.testTag("iat-reset")) { Text("Reset $edits by hand") }
                }
                MapTable(
                    map = target, editable = true, onMapChanged = onEdited, testTagPrefix = "iat-target", decimals = 1,
                    cellColorProvider = { r, c -> if (r to c in over) tq.amber.copy(alpha = 0.25f) else null }
                )
            }
        }
        OverLimits(loads)
    }
}

@Composable
private fun OverLimits(loads: LoadTables) {
    for (o in loads.overLimit) Text(
        "${fmt(0, o.cell.rpm)} rpm, ${degrees(o.cell.iatC)}: ${fmt(1, o.loadPct)} % is over its limit of ${fmt(1, o.limitLoadPct)} % (${o.limit.label}).",
        style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn, modifier = Modifier.padding(top = 4.dp).testTag("iat-over-limit")
    )
}

/** One map, the BIN's beside the proposal. */
@Composable
private fun MapView(map: IntakeTempMap, table: ProposedTable?, refusal: String?, modifier: Modifier) {
    val tq = TqTheme.colors
    Column(modifier.verticalScroll(rememberScrollState())) {
        val changed = table?.changedCells ?: 0
        TableHeading(
            "${map.name} — ${map.title}" + if (changed > 0) ": $changed cells change" else "",
            table?.note ?: refusal ?: "This definition has no ${map.name}."
        )
        if (map == IntakeTempMap.FWFTBRTA && changed > 0) Text(
            "Write this map first: the load to ask for follows the one in the file.",
            style = TqTheme.typography.bodySmall, color = tq.warn, modifier = Modifier.padding(bottom = 4.dp).testTag("iat-write-first")
        )
        if (table != null) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for ((title, values, tag) in listOf(Triple("In the file", table.current, "current"), Triple("Proposed", table.proposed, "proposed"))) {
                Column(Modifier.weight(1f)) {
                    Kicker(title, Modifier.padding(vertical = 4.dp))
                    MapTable(
                        map = values, editable = false, testTagPrefix = "iat-${map.name}-$tag",
                        decimals = if (values.zAxis.all { row -> row.all { it in 0.0..3.0 } }) 4 else 2, // KFTARX and FWFTBRTA are factors
                        cellColorProvider = if (tag == "current") null else { r, c -> tq.lime.copy(alpha = 0.25f).takeIf { differs(table, r, c) } }
                    )
                }
            }
        }
    }
}

private fun differs(table: ProposedTable, r: Int, c: Int): Boolean = table.current.zAxis[r][c] != table.proposed.zAxis[r][c]

@Composable
private fun TableHeading(title: String, note: String) {
    Text(title, style = TqTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
    Text(note, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2, modifier = Modifier.padding(bottom = 4.dp).testTag("iat-view-note"))
}

/** What each engine speed asks for in the coldest air, before and after, and what holds every cold cell. */
@Composable
private fun LimitsView(result: IntakeTempResult, modifier: Modifier) {
    val kftarx = result.kftarx
    if (kftarx == null || result.requests.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("There is no load to limit: see the note above.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2) }
        return
    }
    val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx.current)
    val temperatures = if (rpmOnX) kftarx.current.yAxis else kftarx.current.xAxis
    val rpms = if (rpmOnX) kftarx.current.xAxis else kftarx.current.yAxis
    val cold = temperatures.indices.filter { temperatures[it] < result.referenceC }
    Column(modifier.verticalScroll(rememberScrollState())) {
        TableHeading("Full load in ${degrees(result.coldC)} air", "Load and boost at sea level, and what holds the load at each temperature")
        // Wider than a laptop's window: the rows scroll sideways together.
        Column(Modifier.horizontalScroll(rememberScrollState()).width(RPM_COLUMN + VALUE_COLUMN * 3 + LIMIT_COLUMN * cold.size)) {
            Row {
                TqTableHeaderCell("RPM", Modifier.width(RPM_COLUMN), numeric = true)
                TqTableHeaderCell("At ${fmt(0, result.referenceC)} °C", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Now", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Proposed", Modifier.width(VALUE_COLUMN), numeric = true)
                cold.forEach { TqTableHeaderCell("Limit, ${fmt(0, temperatures[it])} °C", Modifier.width(LIMIT_COLUMN)) }
            }
            result.requests.forEach { q ->
                TqTableRowDivider()
                Row(Modifier.testTag("iat-request-${fmt(0, q.rpm)}"), verticalAlignment = Alignment.CenterVertically) {
                    TqTableCell(fmt(0, q.rpm), Modifier.width(RPM_COLUMN), numeric = true)
                    TqTableCell(request(q.referenceLoadPct, q.referencePressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.coldLoadPct, q.coldPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.proposedColdLoadPct, q.proposedColdPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    val r = rpms.indexOfFirst { it == q.rpm }
                    cold.forEachIndexed { i, t -> TqTableCell(limitAt(result, rpmOnX, r, t).label, Modifier.width(LIMIT_COLUMN).testTag("iat-limit-${fmt(0, q.rpm)}-$i")) }
                }
            }
        }
    }
}

private fun limitAt(result: IntakeTempResult, rpmOnX: Boolean, rpm: Int, temperature: Int): ColdLimit =
    if (rpmOnX) result.limits[temperature][rpm] else result.limits[rpm][temperature]

// ── Write to Binary ───────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WriteSection(state: IntakeTempUiState, writeTarget: WriteTarget, onWrite: (IntakeTempMap) -> Unit) {
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Text("Write to Binary", style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
        PrerequisiteRow("BIN file", state.binFileName ?: "Not loaded", met = state.binLoaded)
        // KFTARX, the map the others go with, is the primary button and stands last, as KFLDRL does in LDRPID.
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for (map in IntakeTempMap.entries.reversed()) {
                val enabled = state.canWrite(map) && writeTarget.isWritable
                val tag = Modifier.testTag("iat-write-${map.name}")
                if (map == IntakeTempMap.KFTARX) TqPrimaryButton(writeTarget.writeLabel(map.name), onClick = { onWrite(map) }, enabled = enabled, modifier = tag)
                else TqOutlineButton(writeTarget.writeLabel(map.name), onClick = { onWrite(map) }, enabled = enabled, modifier = tag)
            }
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            for (map in IntakeTempMap.entries) BoundedWriteStatusLine(
                status = state.outcomes[map].toWriteStatus(), modifier = Modifier.testTag("iat-write-status-${map.name}"), successText = "${map.name} written"
            )
        }
        WriteTargetNote(writeTarget)
        whyOff(state)?.takeIf { writeTarget.isWritable }?.let {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2, modifier = Modifier.padding(top = 4.dp).testTag("iat-write-off"))
        }
    }
}

/** Why write buttons are off, where the page does not say so already. */
private fun whyOff(state: IntakeTempUiState): String? = when {
    !state.binLoaded -> "Load a BIN file to write."
    !state.validPeakLoad -> "Enter a peak load from 50 to 480 %, or clear it."
    state.isAnalyzing -> "Working out the load."
    state.result?.kftarx == null -> null
    IntakeTempMap.entries.none(state::canWrite) -> "Nothing to write: the file has all of this already."
    IntakeTempMap.entries.all(state::canWrite) -> null
    else -> "A map whose button is off has nothing to change."
}
