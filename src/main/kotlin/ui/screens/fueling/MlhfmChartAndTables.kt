package ui.screens.fueling

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.OriginalAndCalculated
import ui.components.tq.Plate
import ui.theme.TqColors
import ui.theme.chartBlue
import ui.theme.chartGreen
import ui.theme.chartRed
import kotlin.math.abs

// Each MLHFM table is one column of values: the pair is as wide as its titles need, and the chart takes the rest.
private val TABLES_WIDTH = 456.dp
private val ROW_HEIGHT = 440.dp

private fun points(curve: Map3d) = curve.yAxis.indices.map { curve.yAxis[it] to curve.zAxis[it][0] }

/**
 * The curves of an MLHFM view: the file's ([file]), the one moved to the car's MAF housing ([starting], named
 * [startingLabel]), and what the logs make of it ([corrected], [fitted]).
 */
internal fun mlhfmSeries(
    colors: TqColors,
    revisionLabel: String,
    file: Map3d,
    starting: Map3d?,
    startingLabel: String?,
    corrected: Map3d?,
    fitted: Map3d?,
): List<ChartSeries> = listOfNotNull(
    "In $revisionLabel" to (file to colors.violet),
    starting?.let { startingLabel.orEmpty() to (it to colors.chartGreen) },
    corrected?.let { "Corrected" to (it to colors.chartRed) },
    fitted?.takeIf { it.yAxis.isNotEmpty() }?.let { "Fitted" to (it to colors.chartBlue) },
).map { (name, line) -> ChartSeries(name, points(line.first), line.second, showLine = true, showPoints = false) }

/** The MLHFM view of Closed Loop and Open Loop: the curve, and beside it the file's table and the one to write. */
@Composable
internal fun MlhfmChartAndTables(
    series: List<ChartSeries>,
    original: Map3d,
    calculated: Map3d,
    onEdited: (Map3d) -> Unit,
    onMapPasted: (Map3d) -> String?,
    onReset: (() -> Unit)?,
) {
    Row(Modifier.fillMaxWidth().height(ROW_HEIGHT), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Plate(
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("mlhfm-chart"),
            contentPadding = PaddingValues(12.dp),
        ) {
            LineChart(series = series, title = "MLHFM", xAxisLabel = "Voltage", yAxisLabel = "kg/hr")
        }
        Plate(modifier = Modifier.width(TABLES_WIDTH).fillMaxHeight(), contentPadding = PaddingValues(12.dp)) {
            OriginalAndCalculated(
                name = "MLHFM",
                original = original,
                calculated = calculated,
                onEdited = onEdited,
                onMapPasted = onMapPasted,
                // Reset is below: in the title row it would leave the title too little room.
                onReset = null,
                tag = "mlhfm",
                modifier = Modifier.fillMaxWidth().weight(1f),
                ringed = { r, c ->
                    val before = original.zAxis.getOrNull(r)?.getOrNull(c)
                    val after = calculated.zAxis.getOrNull(r)?.getOrNull(c)
                    before != null && after != null && abs(after - before) > 1e-4
                },
            )
            // Always there, so the tables do not move when Reset comes and goes.
            Box(Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.CenterEnd) {
                if (onReset != null) {
                    TextButton(onReset, Modifier.fillMaxHeight().testTag("mlhfm-reset"), contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text("Reset")
                    }
                }
            }
        }
    }
}
