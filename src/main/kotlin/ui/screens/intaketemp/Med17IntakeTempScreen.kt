package ui.screens.intaketemp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberMed17IntakeTempViewModel
import domain.math.map.Map3d
import domain.model.intaketemp.Med17LoadView
import domain.model.intaketemp.ProposedTable
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.LabelledCheckbox
import ui.components.MapCellCommit
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.TypedCellActions
import ui.components.WriteBand
import ui.components.mapTableHeight
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqSegmented
import ui.components.tq.TqViewPills
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import kotlin.math.abs

/**
 * MED17 Intake Temp: the logged boost against intake temperature, then LDIATA, the file's I-limit offset by outside-air
 * temperature and, per map switch, its load limit by manifold temperature, written together by one band.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Med17IntakeTempScreen(viewModel: Med17IntakeTempViewModel? = null) {
    val vm = viewModel ?: rememberMed17IntakeTempViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.INTAKE_TEMP)
    val tq = TqTheme.colors

    LaunchedEffect(vm, toolLogs?.signature) { vm.onToolLogsChanged(toolLogs?.files.orEmpty()) }
    LaunchedEffect(state.outcome) {
        if (state.outcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessOutcome()
        }
    }

    PageWithWriteBand(
        band = {
            val proposal = state.proposal
            val names = proposal?.changedNames.orEmpty()
            val writes = proposal?.writes.orEmpty()
            WriteBand(
                title = names.joinToString(" · "),
                what = if (writes.size == 1) names.single() else "${writes.size} maps",
                target = writeTarget,
                enabled = state.canWrite,
                reason = state.writeBlockedReason,
                idle = state.binLoaded && proposal != null && proposal.refusal == null && writes.isEmpty(),
                pending = state.isAnalyzing,
                status = state.outcome.toWriteStatus(),
                onWrite = { vm.write(writeTarget) },
                modifier = Modifier.testTag("iat-band"),
                controls = {
                    if (!state.stock && state.typedCount(Med17IntakeMap.LOAD) > 0) {
                        LabelledCheckbox(
                            "All 10 map switches", state.allSwitches, vm::setAllMapSwitches,
                            Modifier.testTag("iat-all-switches"),
                        )
                    }
                },
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Intake Temp",
                        style = TqTheme.typography.titleLarge,
                        color = tq.text,
                        modifier = Modifier.testTag("iat-title"),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        toolLogs?.let { ToolLogsBar(logs = it) }
                        TqSegmented(
                            options = listOf(false, true),
                            selected = state.showMbar,
                            onSelect = vm::setShowMbar,
                            label = { if (it) "mbar" else "psi" },
                            optionTag = { if (it) "iat-unit-mbar" else "iat-unit-psi" },
                            modifier = Modifier.testTag("iat-boost-unit"),
                        )
                    }
                }
                state.proposal?.ldiata?.takeIf { it.note.isNotEmpty() }?.let {
                    Text(
                        it.note,
                        style = TqTheme.typography.bodySmall,
                        color = tq.text2,
                        modifier = Modifier.padding(top = 6.dp).testTag("iat-note"),
                    )
                }
                state.failure?.let {
                    Text(
                        "The file could not be read: $it",
                        style = TqTheme.typography.bodySmall,
                        color = tq.bad,
                        modifier = Modifier.padding(top = 6.dp).testTag("iat-failure"),
                    )
                }
            }

            BoostAgainstIatChartPlate(state.boostChart, null, state.showMbar, Modifier.fillMaxWidth())

            val proposal = state.proposal
            if (proposal == null) {
                if (state.failure == null && !state.isAnalyzing) {
                    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(24.dp)) {
                        Text(
                            "Open a BIN with its definition to see what the file does with intake temperature.",
                            style = TqTheme.typography.bodyMedium,
                            color = tq.text2,
                        )
                    }
                }
            } else {
                CurvePlate(
                    Med17IntakeMap.LDIATA, "LDIATA", "Boost integrator limit by intake temperature", "LDIATA",
                    "iat-LDIATA", proposal.ldiata, state, vm,
                )
                CurvePlate(
                    Med17IntakeMap.OUTSIDE_AIR, "I-limit by outside air", "% duty by rpm and outside °C",
                    "BstCtl_rIntglLimAmbT_M", "iat-outside-air", proposal.outsideAir, state, vm,
                )
                LoadPlate(proposal.loads, state, vm)
            }
        }
    }
}

/** A table of the file with its new values, open to typing. A table the definition lacks is named. */
@Composable
private fun CurvePlate(
    map: Med17IntakeMap,
    kicker: String,
    title: String,
    symbol: String,
    tag: String,
    table: ProposedTable?,
    state: Med17IntakeUiState,
    vm: Med17IntakeTempViewModel,
) {
    Plate(modifier = Modifier.fillMaxWidth().testTag("iat-panel-${map.name}"), contentPadding = PaddingValues(16.dp)) {
        PlateHeading(kicker, title, table?.changedCells, state.typedCount(map), tag) { vm.reset(map) }
        if (table == null) {
            Missing("$symbol is not in this definition")
        } else {
            MapTable(
                map = table.proposed,
                editable = true,
                onCellsCommitted = { vm.commitCells(map, it) },
                testTagPrefix = tag,
                decimals = map.decimals,
                ringed = { r, c -> abs(table.proposed.zAxis[r][c] - table.current.zAxis[r][c]) > 1e-6 },
                modifier = Modifier.fillMaxWidth()
                    .height((mapTableHeight(table.proposed.zAxis.size) + 70.dp).coerceIn(136.dp, 560.dp)),
            )
        }
    }
}

/** The load limit of the picked map switch: the only one of the page's tables kept per switch, so the picker sits on it. */
@Composable
private fun LoadPlate(loads: List<Med17LoadView>, state: Med17IntakeUiState, vm: Med17IntakeTempViewModel) {
    if (!state.stock && state.switches.size > 1) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Kicker("Map switch")
            TqViewPills(
                views = state.switches,
                selected = state.mapSwitch,
                onSelect = vm::selectMapSwitch,
                label = { it.toString() },
                optionTag = { "iat-switch-$it" },
            )
        }
    }
    Plate(modifier = Modifier.fillMaxWidth().testTag("iat-panel-LOAD"), contentPadding = PaddingValues(16.dp)) {
        val of = if (state.stock) "" else " · map switch ${state.mapSwitch}"
        val shown = loads.firstOrNull()
        PlateHeading(
            "KFRLXTSRN", "Load limit by manifold temperature$of · %", shown?.changed?.size,
            state.typedCount(Med17IntakeMap.LOAD), "iat-KFRLXTSRN",
        ) { vm.reset(Med17IntakeMap.LOAD) }
        state.loadProblem?.let { Missing(it) }
        if (shown == null) return@Plate
        fun map(view: Med17LoadView) = Map3d(
            view.table.rpm.toTypedArray(), view.table.intakeC.toTypedArray(),
            Array(view.loads.size) { view.loads[it].toTypedArray() }
        )
        MapTable(
            map = map(shown),
            editable = true,
            onCellsCommitted = { cells: List<MapCellCommit> -> vm.commitCells(Med17IntakeMap.LOAD, cells) },
            testTagPrefix = "iat-KFRLXTSRN",
            decimals = Med17IntakeMap.LOAD.decimals,
            ringed = { r, c -> (r to c) in shown.changed },
            modifier = Modifier.fillMaxWidth()
                .height((mapTableHeight(shown.loads.size) + 70.dp).coerceIn(136.dp, 400.dp)),
        )
        // One table stands for both fuels only where they would hold the same.
        loads.getOrNull(1)?.takeIf { it.loads != shown.loads }?.let { other ->
            Text(
                "${other.fuel.label} · typed cells go to both fuels",
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.text2,
                modifier = Modifier.padding(top = 12.dp),
            )
            MapTable(
                map = map(other),
                editable = false,
                testTagPrefix = "iat-KFRLXTSRN-ethanol",
                decimals = Med17IntakeMap.LOAD.decimals,
                ringed = { r, c -> (r to c) in other.changed },
                modifier = Modifier.fillMaxWidth()
                    .height((mapTableHeight(other.loads.size) + 70.dp).coerceIn(136.dp, 400.dp)),
            )
        }
    }
}

@Composable
private fun PlateHeading(
    kicker: String,
    title: String,
    changed: Int?,
    typed: Int,
    tag: String,
    onReset: () -> Unit,
) {
    val tq = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker(kicker)
        Text(title, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.weight(1f))
        if (changed != null) {
            Text(
                if (changed > 0) "$changed cells change" else "Unchanged",
                style = TqTheme.typography.monoNumbers,
                color = if (changed > 0) tq.amber else tq.text3,
                modifier = Modifier.testTag("$tag-changed"),
            )
            TypedCellActions(typed, tag, onReset.takeIf { typed > 0 })
        }
    }
}

@Composable
private fun Missing(text: String) {
    Text(
        text,
        style = TqTheme.typography.bodyMedium,
        color = TqTheme.colors.text2,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}
