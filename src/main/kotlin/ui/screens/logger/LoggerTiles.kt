package ui.screens.logger

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import data.logger.LogSample
import data.logger.LogVariable
import data.logs.LogPulls
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Kicker
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.theme.TqTheme
import kotlin.math.roundToInt

private data class TileModel(
    val tag: String,
    val label: String,
    val number: String? = null,
    val unit: String = "",
    /** Shown in place of a number. */
    val placeholder: String = "",
    val sub: String? = null,
    val subWarns: Boolean = false,
)

/** The tile row: one tile per quantity, all of one width, wrapping when the window is narrow. */
@Composable
internal fun LoggerTiles(variables: List<LogVariable>, latest: LogSample?, gearHeaders: List<String>) {
    fun value(variable: LogVariable?): Double? = variable?.let { latest?.values?.getOrNull(it.index) }

    fun tile(tag: String, label: String, names: List<String>, unit: String, sub: String? = null): TileModel {
        val variable = LoggerChannels.find(variables, names)
        val number = value(variable)
        return TileModel(
            tag, label,
            number = number?.let(LoggerChannels::format),
            unit = variable?.unit?.ifBlank { unit } ?: unit,
            placeholder = if (variable == null) "not in this log" else "no sample yet",
            sub = sub.takeIf { number != null },
        )
    }

    val gear = value(LoggerChannels.find(variables, gearHeaders))?.roundToInt()?.takeIf { it > 0 }
    val loadAsked = value(LoggerChannels.find(variables, LoggerChannels.LOAD_REQUESTED))
    val boostAsked = value(LoggerChannels.find(variables, listOf(LoggerChannels.BOOST_REQUESTED)))
    val knocking = LoggerChannels.knockingCylinders(variables, latest)
    val retard = LoggerChannels.largestRetard(variables, latest)

    val tiles = listOf(
        tile("rpm", "RPM", LoggerChannels.RPM, "rpm", gear?.let { "${LoggerChannels.ordinal(it)} gear" }),
        tile("load", "Load", LoggerChannels.LOAD, "%", loadAsked?.let { "asked ${LoggerChannels.format(it)} %" }),
        tile("boost", "Boost", listOf(LoggerChannels.BOOST_ACTUAL), "mbar", boostAsked?.let { "asked ${LoggerChannels.format(it)}" }),
        tile("wastegate", "Wastegate", LoggerChannels.WASTEGATE, "%", "duty"),
        tile("timing", "Timing", LoggerChannels.TIMING, "°KW", "ignition"),
        TileModel(
            "knock", "Knock retard",
            number = retard?.takeIf { latest != null }?.first?.let(LoggerChannels::format),
            unit = retard?.second.orEmpty(),
            placeholder = if (knocking == null) "not logged" else "no sample yet",
            sub = knocking?.takeIf { latest != null }?.let { "${it.first} of ${it.second} cylinders" },
            subWarns = (knocking?.first ?: 0) > 0,
        ),
        tile("coolant", "Coolant", LoggerChannels.COOLANT, "°C"),
    )

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val columns = ((maxWidth + gap) / (132.dp + gap)).toInt().coerceIn(1, tiles.size)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            tiles.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { Tile(it, Modifier.weight(1f)) }
                    if (row.size < columns) Spacer(Modifier.weight((columns - row.size).toFloat()))
                }
            }
        }
    }
}

@Composable
private fun Tile(model: TileModel, modifier: Modifier) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(
        modifier.border(1.dp, colors.line).padding(12.dp).testTag("logger-tile-${model.tag}"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Kicker(model.label)
        val valueTag = Modifier.testTag("logger-tile-${model.tag}-value")
        if (model.number == null) {
            Text(model.placeholder, style = type.bodyMedium, color = colors.text3, modifier = valueTag)
        } else {
            Text(numberWithUnit(model.number, model.unit), style = type.titleLarge.copy(fontFamily = type.monoNumbers.fontFamily), color = colors.text, maxLines = 1, modifier = valueTag)
        }
        model.sub?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (model.subWarns) StatusDot(StatusKind.Warn)
                Text(it, style = type.bodySmall, color = colors.text2, modifier = Modifier.testTag("logger-tile-${model.tag}-sub"))
            }
        }
    }
}

/** The number large and its unit small, as one text. */
@Composable
private fun numberWithUnit(number: String, unit: String): AnnotatedString {
    val small = TqTheme.typography.labelMedium.toSpanStyle().copy(color = TqTheme.colors.text3)
    return buildAnnotatedString {
        append(number)
        if (unit.isNotBlank()) withStyle(small) { append(" $unit") }
    }
}

private const val CHART_SECONDS = 20.0

/** Requested against actual boost over the last 20 s of log time: drawn only when the log carries both channels. */
@Composable
internal fun BoostChart(variables: List<LogVariable>, samples: List<LogSample>) {
    val actual = LoggerChannels.find(variables, listOf(LoggerChannels.BOOST_ACTUAL)) ?: return
    val requested = LoggerChannels.find(variables, listOf(LoggerChannels.BOOST_REQUESTED)) ?: return
    val newest = samples.lastOrNull()?.timestamp ?: return
    val colors = TqTheme.colors
    // The list may be a buffer of a fixed size, so its size cannot be the cache key: the newest sample is.
    val series = remember(samples.size, newest, actual, requested, colors) {
        val window = samples.takeLastWhile { it.timestamp >= newest - CHART_SECONDS }
        fun points(v: LogVariable) = window.mapNotNull { s -> s.values.getOrNull(v.index)?.let { (s.timestamp - newest) to it } }
        listOf(
            ChartSeries("Requested", points(requested), colors.text2, dashed = true),
            ChartSeries("Actual", points(actual), colors.violet),
        )
    }
    val unit = actual.unit.ifBlank { "mbar" }
    val latestRequested = series[0].points.lastOrNull()?.second ?: return
    val latestActual = series[1].points.lastOrNull()?.second ?: return
    val title = "Boost, last 20 s"
    val description = "$title: ${LoggerChannels.format(latestActual)} $unit actual, ${LoggerChannels.format(latestRequested)} $unit requested"
    Column(Modifier.fillMaxWidth().testTag("logger-boost-chart").semantics { contentDescription = description }) {
        Text(title, style = TqTheme.typography.titleMedium, color = colors.text)
        LineChart(series = series, xAxisLabel = "s", yAxisLabel = unit, modifier = Modifier.fillMaxWidth().height(180.dp))
    }
}

/** The gear channel the tiles and pulls read: the one configured in Setup, else ME7Logger's name. */
internal fun gearHeaders(logHeaders: Map<data.contract.Me7LogFileContract.Header, String>): List<String> {
    val header = data.contract.Me7LogFileContract.Header.SELECTED_GEAR_HEADER
    return listOf(logHeaders[header] ?: header.defaultHeader, LogPulls.GEAR).distinct()
}
