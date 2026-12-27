package ui.screens.simulator

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.DraftPrediction
import domain.model.simulator.plant.Predicted
import java.util.Locale
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.screens.ldrpid.BoostDisplay
import ui.theme.TqTheme

private val CHART_HEIGHT = 300.dp

/** The simulated pull of the chosen BIN: the boost its tune asks for and the boost the plant makes. */
@Composable
internal fun PullPlate(cmp: BinComparisonResult, display: BoostDisplay) {
    val tq = TqTheme.colors
    val baro = cmp.candidateResult.conditions.baroMbar
    val steps = cmp.candidateResult.steps
    fun drawn(absoluteMbar: Double) = display.fromRelativeMbar((absoluteMbar - baro).coerceAtLeast(0.0), baro)
    Plate(Modifier.fillMaxWidth().testTag("sim-pull")) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Gear ${cmp.candidateResult.conditions.gear}", style = TqTheme.typography.titleMedium, color = tq.text)
            Kicker(display.unit)
        }
        LineChart(
            series = listOf(
                ChartSeries("Requested", steps.map { it.rpm to drawn(it.plsolMbar) }, tq.amber, dashed = true),
                ChartSeries("Simulated", steps.map { it.rpm to drawn(it.pvdksMbar) }, tq.violet, strokeWidth = 2.5f)
            ),
            modifier = Modifier.fillMaxWidth().height(CHART_HEIGHT).testTag("sim-chart-pull"),
            xAxisLabel = "RPM",
            yAxisLabel = "Boost (${display.unit})"
        )
    }
}

/** The draft against the revision it came from, simulated on the same plant. */
@Composable
internal fun PredictionPlate(prediction: DraftPrediction, from: String, draft: String, display: BoostDisplay) {
    Plate(Modifier.fillMaxWidth().testTag("sim-prediction")) {
        PredictionLine("", from, draft, header = true)
        fun percent(value: Double) = String.format(Locale.ROOT, "%.1f %%", value)
        fun line(label: String, of: Predicted, format: (Double) -> String) = Triple(label, format(of.current), format(of.draft))
        val pressure = { mbar: Double ->
            "${display.format(display.differenceFromMbar(mbar))} ${display.errorUnit}"
        }
        val lines = listOfNotNull(
            prediction.loadDeficit?.let { line("Mean load deficit", it, ::percent) },
            line("Mean pressure error", prediction.pressureError, pressure),
            line("LDRXN → rlsol", prediction.torqueOk, ::percent),
            line("pssol → pvdks", prediction.boostOk, ::percent),
            prediction.airflowOk?.let { line("pvdks → rl_w", it, ::percent) }
        )
        lines.forEachIndexed { index, (label, current, after) ->
            PredictionLine(label, current, after, tag = "sim-prediction-$index")
        }
        Text(
            "Convergence ${String.format(Locale.ROOT, "%.0f %%", prediction.improvementPercent)}",
            style = TqTheme.typography.bodyMedium,
            color = TqTheme.colors.text,
            modifier = Modifier.padding(top = 6.dp).testTag("sim-prediction-convergence")
        )
    }
}

@Composable
private fun PredictionLine(label: String, current: String, draft: String, header: Boolean = false, tag: String? = null) {
    val style = if (header) TqTheme.typography.labelMedium else TqTheme.typography.bodyMedium
    val color = if (header) TqTheme.colors.text2 else TqTheme.colors.text
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier)) {
        Text(label, Modifier.weight(2f), style = style, color = color)
        Text(current, Modifier.weight(1f), style = style, color = color, textAlign = TextAlign.End)
        Text(draft, Modifier.weight(1f), style = style, color = color, textAlign = TextAlign.End)
    }
}
