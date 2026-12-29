package ui.screens.ldrpid

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.LdrpidCalculator
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.UppercaseLabel
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

internal fun BoostTracking.Row.physicalPressure() = copy(
    requested = requested?.div(pressureUnit),
    logged = logged?.div(pressureUnit),
    ambient = ambient?.div(pressureUnit),
    pressureUnit = 1.0,
)

/** Requested and logged boost over rpm with the signed error, beside the overshoot and the share within ±50 mbar. */
@Composable
internal fun TrackingView(state: LdrpidUiState, display: BoostDisplay) {
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        Kicker(display.unit)
        BoostOverRpm(state.tracking, display, Modifier.fillMaxWidth().height(340.dp).testTag("ldrpid-tracking-chart"))
        Spacer(Modifier.height(12.dp))
        ErrorStrip(state.tracking, display)
    }
    Spacer(Modifier.height(12.dp))
    Diagnostics(state.logDiagnostics, state.setpointLine)
}

/** Requested (dashed) against logged boost, by rpm: what Tracking and PID gains draw. */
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

@Composable
private fun Diagnostics(diagnostics: List<LdrpidCalculator.LogDiagnosticRow>, setpointLine: String?) {
    val tq = TqTheme.colors
    Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Kicker("Measured WOT log diagnostics")
        Spacer(Modifier.height(6.dp))
        if (setpointLine != null) {
            Text(
                text = setpointLine,
                style = TqTheme.typography.bodySmall,
                color = tq.text2,
                modifier = Modifier.padding(top = 2.dp).testTag("ldrpid-setpoint-source")
            )
        }
        Spacer(Modifier.height(12.dp))

        val headStyle = TqTheme.typography.labelSmall
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for ((title, width) in listOf(
                "RPM" to 64, "WOT rows" to 104, "Duty cells" to 90, "Avg |error|" to 110, "Overshoot" to 110, "Within ±50" to 96
            )) {
                UppercaseLabel(label = title, style = headStyle, color = tq.text3, modifier = Modifier.width(width.dp))
            }
        }
        HorizontalDivider(color = tq.line)

        val numbers = TqTheme.typography.monoNumbers
        for (row in diagnostics) {
            val rpm = row.rpm.toInt()
            val within = row.percentWithinTolerance
            val noError = if (row.sampleCount == 0) "—" else "Not logged"
            val tone = within?.let { withinTone(it) }
            val withinColor = when (tone) {
                null -> tq.text3
                WithinTone.GOOD -> tq.lime
                WithinTone.POOR -> tq.amber
                WithinTone.MIXED -> tq.text
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp).testTag("ldrpid-diagnostic-$rpm"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("$rpm", style = numbers, color = tq.text, modifier = Modifier.width(64.dp).testTag("ldrpid-diagnostic-$rpm-rpm"))
                Text(
                    row.sampleCount.toString(), style = numbers, color = if (row.sampleCount == 0) tq.text3 else tq.text,
                    modifier = Modifier.width(104.dp).testTag("ldrpid-diagnostic-$rpm-samples")
                )
                Text(
                    row.measuredDutyCells.toString(), style = numbers, color = tq.text2,
                    modifier = Modifier.width(90.dp).testTag("ldrpid-diagnostic-$rpm-duty-cells")
                )
                Text(
                    row.averageAbsolutePressureErrorMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: noError,
                    style = numbers, color = if (row.averageAbsolutePressureErrorMbar == null) tq.text3 else tq.text,
                    modifier = Modifier.width(110.dp).testTag("ldrpid-diagnostic-$rpm-avg-error")
                )
                Text(
                    row.maximumOvershootMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: noError,
                    style = numbers, color = if (row.maximumOvershootMbar == null) tq.text3 else tq.text,
                    modifier = Modifier.width(110.dp).testTag("ldrpid-diagnostic-$rpm-overshoot")
                )
                Text(
                    within?.let { withinText(it) } ?: noError,
                    style = numbers, color = withinColor,
                    modifier = Modifier.width(96.dp).testTag("ldrpid-diagnostic-$rpm-within-tolerance")
                        .semantics { tone?.let { stateDescription = it.name.lowercase() } }
                )
            }
        }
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
