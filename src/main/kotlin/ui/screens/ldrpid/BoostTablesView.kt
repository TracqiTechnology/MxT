package ui.screens.ldrpid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ui.components.MapAxis
import ui.components.OriginalAndCalculated
import ui.components.sampleCountColorProvider
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqSegmented
import ui.theme.TqTheme

private val TABLES_HEIGHT = 460.dp

/** The map the file holds, with rpm on the rows as the calculated one has it. */
private fun rowsByRpm(map: Map3d) = if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) Map3d.transpose(map) else map

/** A map pasted with its axes replaces the calculated one, when it has the same size. */
private fun pasteInto(current: Map3d?, pasted: Map3d, apply: (Map3d) -> Unit): String? {
    val shown = current ?: return "There is no calculated table to paste over"
    if (pasted.zAxis.size != shown.zAxis.size || pasted.zAxis.firstOrNull()?.size != shown.zAxis.firstOrNull()?.size) {
        return "The pasted map is not ${shown.zAxis.size} × ${shown.zAxis.firstOrNull()?.size ?: 0}"
    }
    apply(Map3d(shown.xAxis.clone(), shown.yAxis.clone(), pasted.zAxis))
    return null
}

@Composable
internal fun KfldrlView(state: LdrpidUiState, onEdited: (Map3d) -> Unit, onReset: () -> Unit) {
    state.proposal?.kfldrlNote?.let { StrategyNote(it, "ldrpid-kfldrl-note") }
    OriginalAndCalculated(
        name = "KFLDRL",
        original = state.kfldrlPair?.second?.let(::rowsByRpm),
        calculated = state.kfldrlMap,
        onEdited = onEdited,
        onReset = onReset.takeIf { state.editedKfldrl != null },
        tag = "ldrpid-kfldrl",
        modifier = Modifier.fillMaxWidth().height(TABLES_HEIGHT),
        onMapPasted = { pasteInto(state.kfldrlMap, it, onEdited) },
        cellColorProvider = sampleCountColorProvider(state.kfldrlSampleCounts, TqTheme.colors)
    )
}

@Composable
internal fun KfldimxView(state: LdrpidUiState, onEdited: (Map3d) -> Unit, onReset: () -> Unit) {
    if (state.kfldimxAxisNotices.isNotEmpty()) {
        Plate(
            Modifier.fillMaxWidth().testTag("ldrpid-kfldimx-axis-notice"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
        ) {
            for (notice in state.kfldimxAxisNotices) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(StatusKind.Warn)
                    Text(notice, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    state.proposal?.kfldimxNote?.let { StrategyNote(it, "ldrpid-kfldimx-note") }
    state.kfldimxXAxis?.let { axis ->
        Kicker("KFLDIMX load axis", Modifier.padding(vertical = 4.dp))
        MapAxis(data = axis, editable = false, testTagPrefix = "ldrpid-kfldimx-x")
        Spacer(Modifier.height(8.dp))
    }
    OriginalAndCalculated(
        name = "KFLDIMX",
        original = state.kfldimxPair?.second?.let(::rowsByRpm),
        calculated = state.kfldimxMap,
        onEdited = onEdited,
        onReset = onReset.takeIf { state.editedKfldimx != null },
        tag = "ldrpid-kfldimx",
        modifier = Modifier.fillMaxWidth().height(TABLES_HEIGHT),
        onMapPasted = { pasteInto(state.kfldimxMap, it, onEdited) },
        cellColorProvider = sampleCountColorProvider(state.kfldimxSampleCounts, TqTheme.colors)
    )
}

/** Why the car's boost-control strategy keeps a map as the file has it. */
@Composable
private fun StrategyNote(note: String, tag: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        StatusDot(StatusKind.Warn)
        Text(note, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    }
}

/** Which of the file's two load axes KFLDIMX is read with. */
@Composable
internal fun KfldimxAxisChoice(state: LdrpidUiState, onChoose: (Int) -> Unit) {
    val options = state.kfldimxAxisOptions
    if (options.size < 2) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Kicker("Load axis")
        TqSegmented(
            options = options.indices.toList(),
            selected = state.kfldimxAxisChoice,
            onSelect = onChoose,
            label = { options[it] },
            optionTag = { "ldrpid-kfldimx-axis-choice-$it" },
            modifier = Modifier.testTag("ldrpid-kfldimx-axis-choice")
        )
    }
}
