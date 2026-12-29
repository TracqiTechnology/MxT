package ui.screens.simulator

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.replay.EcuSignal
import domain.model.simulator.replay.EngineSignal
import domain.model.simulator.replay.ReplayReport
import domain.model.simulator.replay.ReplaySignal
import ui.components.tq.ChipKind
import ui.components.tq.TqChip
import ui.screens.projects.projectColors
import ui.theme.TqTheme
import java.util.Locale

/** How far each half of the simulator was from the logs on its own; a half with nothing to score shows nothing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplayErrorBadges(report: ReplayReport?, defaulted: Set<SimulatedFigure>) {
    report ?: return
    if (report.ecu.isEmpty() && report.engine.isEmpty()) return
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, androidx.compose.ui.Alignment.End),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        ReplayBadge("ECU", EcuSignal.entries, report.ecu, defaulted.isNotEmpty(), "sim-replay-ecu")
        ReplayBadge("Engine", EngineSignal.entries, report.engine, defaulted = false, "sim-replay-engine")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReplayBadge(half: String, signals: List<ReplaySignal>, errors: Map<String, Double>, defaulted: Boolean, tag: String) {
    val found = signals.mapNotNull { signal -> errors[signal.key]?.let { signal to it } }
    if (found.isEmpty()) return
    val c = projectColors()
    FlowRow(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(c.plate)
            .border(1.dp, c.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically
    ) {
        Text("$half:", style = TqTheme.typography.monoNumbers, color = c.text2)
        found.forEach { (signal, error) ->
            Text(replayFigure(signal, error), style = TqTheme.typography.monoNumbers, color = c.text, modifier = Modifier.testTag("$tag-${signal.key}"))
        }
        if (defaulted) TqChip("default", ChipKind.Warn, Modifier.testTag("$tag-default"), small = true)
    }
}

internal fun replayFigure(signal: ReplaySignal, error: Double): String {
    val value = String.format(Locale.ROOT, "%.${signal.decimals}f", error)
    // Units written against the number: %, degrees. λ is the quantity's own name, not a unit to repeat.
    val unit = when (signal.unit) {
        "%", "°" -> signal.unit
        "λ" -> ""
        else -> " ${signal.unit}"
    }
    return "${signal.title} ±$value$unit"
}
