package ui.screens.enginespeed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberIdleViewModel
import domain.math.map.Map3d
import domain.model.me7settings.IdleCurve
import ui.components.MapTable
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqOutlineButton
import ui.theme.TqTheme

private val labels = mapOf("NLLM" to "NLLM · out of gear", "NFSM" to "NFSM · in gear")

/** The two idle curves, in one table where they read the same temperatures. */
@Composable
fun IdleScreen() {
    val viewModel = rememberIdleViewModel()
    val state by viewModel.state.collectAsState()
    val view = state.view
    val typed = state.edits.typed.values.sumOf { it.size }
    SettingsPageScaffold(
        state = state,
        names = view?.curves?.map { it.name }.orEmpty(),
        tag = "idle-page",
        onWrite = { viewModel.write(state.target) },
    ) {
        if (view == null) return@SettingsPageScaffold
        val curves = view.curves
        if (curves.isNotEmpty()) {
            PlatePair(
                first = { modifier ->
                    SettingsPlate("Idle speed", modifier) {
                        NumberRow(
                            if (curves.size > 1) "Raise both by" else "Raise by", "rpm",
                            state.edits.raise, state.edits.raise != 0.0, "idle-raise-field",
                        ) { viewModel.raise(it ?: 0.0) }
                    }
                },
                second = null,
            )
        }
        NotFound(state.missing)
        val shared = curves.map { it.temperatures }.distinct().size <= 1
        if (!shared) {
            Text(
                "Temperature axes differ",
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.warn,
                modifier = Modifier.testTag("idle-axes-differ"),
            )
        }
        val tables = if (shared) listOf(curves).filter { it.isNotEmpty() } else curves.map { listOf(it) }
        if (typed > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$typed by hand", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                TqOutlineButton("Reset", onClick = viewModel::reset, small = true, modifier = Modifier.testTag("idle-reset"))
            }
        }
        tables.forEach { rows -> IdleTable(rows, view.proposed, viewModel) }
    }
}

@Composable
private fun IdleTable(rows: List<IdleCurve>, proposed: Map<String, List<Double>>, viewModel: IdleViewModel) {
    val temperatures = rows.first().temperatures
    val map = Map3d(
        temperatures.toTypedArray(),
        Array(rows.size) { it.toDouble() },
        Array(rows.size) { proposed.getValue(rows[it].name).toTypedArray() },
    )
    Plate(Modifier.fillMaxWidth()) {
        Kicker(rows.joinToString(" · ") { it.name } + " · rpm over °C")
        MapTable(
            map = map,
            testTagPrefix = "idle-" + rows.joinToString("-") { it.name },
            rowLabels = rows.map { labels[it.name] ?: it.name },
            ringed = { row, column -> map.zAxis[row][column] != rows[row].values[column] },
            onCellsCommitted = { cells ->
                cells.groupBy { it.row }.forEach { (row, inRow) ->
                    viewModel.type(rows[row].name, inRow.associate { it.column to it.value })
                }
            },
        )
    }
}
