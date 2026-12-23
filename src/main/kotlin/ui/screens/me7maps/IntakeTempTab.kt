package ui.screens.me7maps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.intaketemp.ColdLimit
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.ProposedTable
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqPrimaryButton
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
private val TOUCH_TARGET: Dp = 44.dp

private fun fmt(decimals: Int, value: Double): String = String.format(Locale.ROOT, "%.${decimals}f", value)
private fun degrees(c: Double): String = "${fmt(0, c)} °C (${fmt(0, c * 9 / 5 + 32)} °F)"
private fun request(loadPct: Double, pressure: Double): String = "${fmt(0, loadPct)} %  ${fmt(1, (pressure - SEA_LEVEL_HPA) * HPA_TO_PSI)} psi"

/** Limits & MAP's Intake Temp tab: what cold air may add, engine speed by engine speed, and the tables that ask for it. */
@Composable
internal fun IntakeTempTab(state: Me7ProtectionUiState, writeTarget: WriteTarget, vm: Me7ProtectionViewModel) {
    val tab = state.intakeTemp
    val toolLogs = rememberToolLogs(LogTool.INTAKE_TEMP)
    LaunchedEffect(vm, toolLogs?.signature, state.calibrationKey) { vm.refreshIntakeTemp(toolLogs?.files.orEmpty()) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Load and boost in cold air", style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
                Text(
                    "Holds the boost the file asks for in mild air and takes the extra load denser air brings, up to what each engine speed can use. " +
                        "Logs refine it: knock, injector time, boost and load at different temperatures.",
                    style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2
                )
                toolLogs?.let { ToolLogsBar(logs = it) }
                OutlinedTextField(
                    value = tab.peakLoadText,
                    onValueChange = vm::updateIntakeTempPeakLoad,
                    label = { Text("Peak load (%)") },
                    placeholder = { tab.result?.let { Text(fmt(1, it.peakLoadPct)) } },
                    supportingText = { Text(if (tab.validPeakLoad) "Cold air adds no load above this. Empty: LDRXN's own peak." else "Enter a load from 50 to 480 %.") },
                    isError = !tab.validPeakLoad,
                    singleLine = true,
                    modifier = Modifier.width(320.dp).testTag("me7-iat-peak")
                )
                if (tab.isAnalyzing) LinearProgressIndicator(Modifier.fillMaxWidth())
                tab.result?.notes?.forEach { Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2, modifier = Modifier.testTag("me7-iat-note")) }
                tab.failure?.let { Text("The proposal could not be worked out: $it", style = TqTheme.typography.bodySmall, color = TqTheme.colors.bad, modifier = Modifier.testTag("me7-iat-failure")) }
                if (tab.result == null && tab.failure == null && !tab.isAnalyzing && tab.validPeakLoad) {
                    Text("Open a BIN with its definition to see its intake temperature tables.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
                }
            }
        }

        tab.result?.let { result ->
            if (result.requests.isNotEmpty()) RequestsPlate(result)
            listOfNotNull(result.kftarx, result.ldiata, result.kfldrl, result.fwftbrta).forEach { table ->
                TablePlate(table, included = table.definition.tableName !in tab.leftOut) { vm.setIntakeTempTableIncluded(table.definition.tableName, it) }
            }
            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TqPrimaryButton(
                        text = writeTarget.writeLabel(tab.toWrite.joinToString(" + ") { it.definition.tableName }.ifEmpty { "nothing" }),
                        onClick = { vm.requestIntakeTempWrite(writeTarget) },
                        enabled = state.binLoaded && tab.toWrite.isNotEmpty() && writeTarget.isWritable,
                        modifier = Modifier.testTag("me7-iat-write-button")
                    )
                    WriteStatusLine(status = tab.writeOutcome.toWriteStatus(), modifier = Modifier.testTag("me7-iat-write-status"))
                }
                WriteTargetNote(writeTarget)
            }
        }
    }
}

/** What each engine speed asks for in the coldest air, before and after, and what holds every cold cell. */
@Composable
private fun RequestsPlate(result: IntakeTempResult) {
    val kftarx = result.kftarx ?: return
    val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx.current)
    val temperatures = if (rpmOnX) kftarx.current.yAxis else kftarx.current.xAxis
    val rpms = if (rpmOnX) kftarx.current.xAxis else kftarx.current.yAxis
    val cold = temperatures.indices.filter { temperatures[it] < result.referenceC }
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Kicker("Full load in ${degrees(result.coldC)} air")
        // Wider than a laptop's window: the rows scroll sideways together.
        Column(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()).width(RPM_COLUMN + VALUE_COLUMN * 3 + LIMIT_COLUMN * cold.size)) {
            Row {
                TqTableHeaderCell("RPM", Modifier.width(RPM_COLUMN), numeric = true)
                TqTableHeaderCell("At ${fmt(0, result.referenceC)} °C", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Now", Modifier.width(VALUE_COLUMN), numeric = true)
                TqTableHeaderCell("Proposed", Modifier.width(VALUE_COLUMN), numeric = true)
                cold.forEach { TqTableHeaderCell("Limit, ${fmt(0, temperatures[it])} °C", Modifier.width(LIMIT_COLUMN)) }
            }
            result.requests.forEach { q ->
                TqTableRowDivider()
                Row(Modifier.testTag("me7-iat-request-${fmt(0, q.rpm)}"), verticalAlignment = Alignment.CenterVertically) {
                    TqTableCell(fmt(0, q.rpm), Modifier.width(RPM_COLUMN), numeric = true)
                    TqTableCell(request(q.referenceLoadPct, q.referencePressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.coldLoadPct, q.coldPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    TqTableCell(request(q.proposedColdLoadPct, q.proposedColdPressure), Modifier.width(VALUE_COLUMN), numeric = true)
                    val r = rpms.indexOfFirst { it == q.rpm }
                    cold.forEachIndexed { i, t -> TqTableCell(limitAt(result, rpmOnX, r, t).label, Modifier.width(LIMIT_COLUMN).testTag("me7-iat-limit-${fmt(0, q.rpm)}-$i")) }
                }
            }
        }
    }
}

private fun limitAt(result: IntakeTempResult, rpmOnX: Boolean, rpm: Int, temperature: Int): ColdLimit =
    if (rpmOnX) result.limits[temperature][rpm] else result.limits[rpm][temperature]

/** One table, the BIN's beside the proposal, and whether the write takes it along. */
@Composable
private fun TablePlate(table: ProposedTable, included: Boolean, onIncluded: (Boolean) -> Unit) {
    val name = table.definition.tableName
    val changed = table.changedCells
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Row(
            Modifier.toggleable(value = included && changed > 0, enabled = changed > 0, role = Role.Checkbox, onValueChange = onIncluded).heightIn(min = TOUCH_TARGET).testTag("me7-iat-include-$name"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(checked = included && changed > 0, onCheckedChange = null, enabled = changed > 0)
            Text(if (changed > 0) "$name: $changed cells change" else name, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
        }
        Text(table.note, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2, modifier = Modifier.padding(vertical = 8.dp).testTag("me7-iat-note-$name"))
        if (changed == 0) return@Plate
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SideBySide("In the file", table.current, "me7-iat-$name-current", Modifier.weight(1f))
            SideBySide("Proposed", table.proposed, "me7-iat-$name-proposed", Modifier.weight(1f))
        }
    }
}

@Composable
private fun SideBySide(title: String, map: Map3d, tag: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Kicker(title)
        MapTable(
            map = map, editable = false, testTagPrefix = tag,
            decimals = if (map.zAxis.all { row -> row.all { it in 0.0..3.0 } }) 4 else 2 // KFTARX and FWFTBRTA are factors
        )
    }
}
