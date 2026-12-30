package ui.screens.ldrpid

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import domain.model.ldrpid.BoostTracking
import ui.components.ChartSeries
import ui.components.LineChart
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

internal fun BoostTracking.Row.physicalPressure() = copy(
    requested = requested?.div(pressureUnit),
    logged = logged?.div(pressureUnit),
    ambient = ambient?.div(pressureUnit),
    pressureUnit = 1.0,
)

/** Requested (dashed) against logged boost, by rpm: what PID gains draws. */
@Composable
internal fun BoostOverRpm(rows: List<BoostTracking.Row>, display: BoostDisplay, modifier: Modifier) {
    val colors = TqTheme.colors
    fun series(value: (BoostTracking.Row) -> Double?) = rows.map { it.physicalPressure() }.mapNotNull { row ->
        val boost = value(row) ?: return@mapNotNull null
        row.rpm to display.fromRelativeMbar(boost, row.ambient ?: 1013.0)
    }
    LineChart(
        series = listOf(
            ChartSeries("Requested", series { it.requested }, colors.text2, dashed = true),
            ChartSeries("Logged", series { it.logged }, colors.violet)
        ),
        xAxisLabel = "rpm",
        yAxisLabel = display.unit,
        modifier = modifier
    )
}

private val STRIP_CELL = 56.dp
private val STRIP_LABEL = 140.dp

@Composable
internal fun ErrorStrip(rows: List<BoostTracking.Row>, display: BoostDisplay) {
    val colors = TqTheme.colors
    val numbers = TqTheme.typography.monoNumbers
    val errors = rows.map { row -> row.error?.div(row.pressureUnit)?.let(display::differenceFromMbar) }
    val largest = errors.maxOfOrNull { abs(it ?: 0.0) }?.takeIf { it > 0.0 } ?: 1.0
    Column(Modifier.horizontalScroll(rememberScrollState()).testTag("ldrpid-tracking-errors")) {
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("rpm", style = numbers, color = colors.text3, modifier = Modifier.width(STRIP_LABEL))
            for (row in rows) {
                Text(
                    "${row.rpm.toInt()}", style = numbers, color = colors.text3, textAlign = TextAlign.Center,
                    modifier = Modifier.width(STRIP_CELL)
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Boost error (${display.errorUnit})", style = numbers, color = colors.text, modifier = Modifier.width(STRIP_LABEL))
            errors.forEachIndexed { index, error ->
                Text(
                    error?.let { signed(it, display) } ?: "—",
                    style = numbers, color = if (error == null) colors.text3 else colors.text, textAlign = TextAlign.Center,
                    modifier = Modifier.width(STRIP_CELL)
                        .background(colors.violet.copy(alpha = (0.45 * abs(error ?: 0.0) / largest).toFloat()))
                        .padding(vertical = 4.dp)
                        .testTag("ldrpid-tracking-error-${rows[index].rpm.toInt()}")
                )
            }
        }
    }
}

private fun signed(value: Double, display: BoostDisplay): String {
    val text = display.format(value)
    return when {
        text.trimStart('-').all { it == '0' || it == '.' } -> display.format(0.0)
        value > 0 -> "+$text"
        else -> text
    }
}

/** How the "Within ±50" share of an rpm row is shown (screens.md section 5). */
internal enum class WithinTone { GOOD, MIXED, POOR }

/** The share as the row shows it: a whole percent. */
internal fun withinText(percent: Double): String = "${shownPercent(percent)}%"

private fun shownPercent(percent: Double): Int = String.format(Locale.ROOT, "%.0f", percent).toInt()

/**
 * Lime ([WithinTone.GOOD]) from 50 %, amber ([WithinTone.POOR]) below 20 %, plain between. Decided on the percent
 * the row shows ([withinText]), so a row that reads "50%" is lime and one that reads "20%" is plain.
 */
internal fun withinTone(percent: Double): WithinTone {
    val shown = shownPercent(percent)
    return when {
        shown >= 50 -> WithinTone.GOOD
        shown < 20 -> WithinTone.POOR
        else -> WithinTone.MIXED
    }
}
