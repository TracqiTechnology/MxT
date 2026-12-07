package ui.screens.logger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logger.LogSample
import data.logger.LogVariable
import data.logger.LoggerStatus
import data.logs.ProjectAccess
import data.parser.ecu.EcuFile
import data.project.Car
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import ui.theme.TqTheme

/** What happened to the last recording: nothing yet, saved into a revision, or not saved. */
sealed interface RecordingSave {
    data object None : RecordingSave
    data class Saved(val revision: Int, val fileName: String) : RecordingSave
    data class Failed(val revision: Int?, val reason: String) : RecordingSave
}

/** The channels the Logger's tiles and boost chart read, by the names ME7Logger gives them. */
internal object LoggerChannels {
    val RPM = listOf("nmot", "nmot_w")
    val LOAD = listOf("rl_w", "rl")
    val COOLANT = listOf("tmot")
    const val BOOST_ACTUAL = "pvdks_w"
    const val BOOST_REQUESTED = "plsol_w"
    val WASTEGATE = listOf("ldtvm")
    val TIMING = listOf("zwout")
    const val KNOCK_PREFIX = "dwkrz_"

    fun find(variables: List<LogVariable>, names: List<String>): LogVariable? =
        names.firstNotNullOfOrNull { n -> variables.firstOrNull { it.name.equals(n, ignoreCase = true) } }

    /** The knock-retard channels of the log, one per cylinder. */
    fun knock(variables: List<LogVariable>): List<LogVariable> =
        variables.filter { it.name.startsWith(KNOCK_PREFIX, ignoreCase = true) }

    /** Cylinders pulling timing right now: "k of n". Null when the log carries no `dwkrz_*`. */
    fun knockingCylinders(variables: List<LogVariable>, sample: LogSample?): Pair<Int, Int>? {
        val channels = knock(variables).ifEmpty { return null }
        val k = channels.count { (sample?.values?.getOrNull(it.index) ?: 0.0) > 0.0 }
        return k to channels.size
    }

    /** The largest knock retard of the channels in this row, with the unit the log gives them; null when no `dwkrz_*` is logged. */
    fun largestRetard(variables: List<LogVariable>, sample: LogSample?): Pair<Double, String>? {
        val channels = knock(variables).ifEmpty { return null }
        val values = channels.mapNotNull { sample?.values?.getOrNull(it.index) }.ifEmpty { return null }
        return values.max() to channels.first().unit.ifBlank { "°KW" }
    }

    fun format(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString() else "%.1f".format(value)
}

/**
 * The Logger's strip for an open car: where recordings go, what the logger is doing, and tiles for the
 * channels the log carries. A channel the log does not carry reads "not in this log" instead of a value.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LoggerRevisionPanel(
    car: Car,
    status: LoggerStatus,
    variables: List<LogVariable>,
    latest: LogSample?,
    recent: List<LogSample>,
    save: RecordingSave,
    ecu: EcuFile?,
    /** The revision the running recording is frozen to; null while nothing records. */
    recordingTarget: Int?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = projectColors()
    // A recording goes to the revision that was on the car when it started; before that, to the one on the car now.
    val revision = recordingTarget?.let { n -> car.revisions.firstOrNull { it.number == n } } ?: ProjectAccess.onTheCar(car)
    val changes by ProjectAccess.logs().changes.collectAsState()
    val count = remember(car, revision, changes) { revision?.let { ProjectAccess.logs().count(car.id, it.number) } ?: 0 }

    Plate(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), contentPadding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (revision == null) "No revision is marked as on the car: mark one in Revisions to record logs"
                    else "Logs go to R${revision.number} · ${revision.name}" +
                        " · $count ${if (count == 1) "log" else "logs"}",
                    style = ProjectType.title(), color = c.text, modifier = Modifier.testTag("logger-logs-go-to"),
                )
                val facts = listOfNotNull(
                    ecu?.partNumber?.takeIf { it.isNotBlank() }?.let { "part $it" },
                    ecu?.swVersion?.takeIf { it.isNotBlank() }?.let { "software $it" },
                ).joinToString(" · ")
                if (facts.isNotEmpty()) {
                    Text(".ecu file: $facts", style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("logger-ecu-facts"))
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val (kind, text) = when {
                    status == LoggerStatus.LOGGING -> StatusKind.Recording to "Recording"
                    save is RecordingSave.Failed -> StatusKind.Bad to
                        (save.revision?.let { "Couldn't save to R$it: ${save.reason}" } ?: "Couldn't save the recording: ${save.reason}")
                    save is RecordingSave.Saved -> StatusKind.Ok to "Saved to R${save.revision} as ${save.fileName}"
                    status == LoggerStatus.CONNECTED -> StatusKind.Ok to "Connected"
                    status == LoggerStatus.ERROR -> StatusKind.Bad to "Error"
                    status == LoggerStatus.CONNECTING -> StatusKind.Warn to "Connecting"
                    else -> StatusKind.Warn to "Not connected"
                }
                StatusDot(kind)
                Text(text, style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("logger-state"))
                if (save is RecordingSave.Failed && status != LoggerStatus.LOGGING) {
                    TqOutlineButton("Retry", onRetry, modifier = Modifier.testTag("logger-retry-save"))
                }
            }

            if (variables.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile("rpm", "Engine speed", LoggerChannels.find(variables, LoggerChannels.RPM), latest, "rpm")
                    Tile("load", "Load", LoggerChannels.find(variables, LoggerChannels.LOAD), latest, "%")
                    Tile("boost", "Boost pressure", LoggerChannels.find(variables, listOf(LoggerChannels.BOOST_ACTUAL)), latest, "mbar")
                    Tile("wastegate", "Wastegate duty", LoggerChannels.find(variables, LoggerChannels.WASTEGATE), latest, "%")
                    Tile("timing", "Ignition timing", LoggerChannels.find(variables, LoggerChannels.TIMING), latest, "°KW")
                    Tile("coolant", "Coolant", LoggerChannels.find(variables, LoggerChannels.COOLANT), latest, "°C")
                    KnockTile(variables, latest)
                }
                BoostChart(variables, recent)
            }
        }
    }
}

@Composable
private fun TileFrame(tag: String, title: String, body: @Composable () -> Unit) {
    val c = projectColors()
    Column(
        Modifier.widthIn(min = 150.dp).testTag("logger-tile-$tag"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, style = ProjectType.small(), color = c.text2)
        body()
    }
}

@Composable
private fun Tile(tag: String, title: String, variable: LogVariable?, latest: LogSample?, unit: String) {
    val c = projectColors()
    TileFrame(tag, title) {
        val value = variable?.let { latest?.values?.getOrNull(it.index) }
        when {
            variable == null -> Text("not in this log", style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-tile-$tag-value"))
            value == null -> Text("no sample yet", style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-tile-$tag-value"))
            else -> Text(
                "${LoggerChannels.format(value)} ${variable.unit.ifBlank { unit }}".trim(),
                style = ProjectType.title(), color = c.text, modifier = Modifier.testTag("logger-tile-$tag-value"),
            )
        }
    }
}

@Composable
private fun KnockTile(variables: List<LogVariable>, latest: LogSample?) {
    val c = projectColors()
    TileFrame("knock", "Knock retard") {
        val knock = LoggerChannels.knockingCylinders(variables, latest)
        when {
            knock == null -> Text("not in this log", style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-tile-knock-value"))
            latest == null -> Text("no sample yet", style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-tile-knock-value"))
            else -> {
                Text(
                    "${knock.first} of ${knock.second} cylinders",
                    style = ProjectType.title(), color = c.text, modifier = Modifier.testTag("logger-tile-knock-value"),
                )
                LoggerChannels.largestRetard(variables, latest)?.let { (value, unit) ->
                    Text(
                        "largest retard ${LoggerChannels.format(value)} $unit",
                        style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("logger-tile-knock-largest"),
                    )
                }
            }
        }
    }
}

/** Actual against requested boost: drawn only when the log carries both channels. */
@Composable
private fun BoostChart(variables: List<LogVariable>, recent: List<LogSample>) {
    val actual = variables.firstOrNull { it.name.equals(LoggerChannels.BOOST_ACTUAL, ignoreCase = true) } ?: return
    val requested = variables.firstOrNull { it.name.equals(LoggerChannels.BOOST_REQUESTED, ignoreCase = true) } ?: return
    val colors = TqTheme.colors
    // The buffer holds a fixed number of samples once full, so its size cannot be the cache key: the newest sample is.
    val newest = recent.lastOrNull()?.timestamp
    val series = remember(recent.size, newest, actual, requested) {
        listOf(
            ChartSeries("Boost (actual)", recent.mapNotNull { s -> s.values.getOrNull(actual.index)?.let { s.timestamp to it } }, colors.violet),
            ChartSeries("Boost (requested)", recent.mapNotNull { s -> s.values.getOrNull(requested.index)?.let { s.timestamp to it } }, colors.lime),
        )
    }
    val latestActual = series[0].points.lastOrNull()?.second
    val latestRequested = series[1].points.lastOrNull()?.second
    if (latestActual != null && latestRequested != null) {
        Text(
            "Latest: ${LoggerChannels.format(latestActual)} mbar actual, ${LoggerChannels.format(latestRequested)} mbar requested",
            style = ProjectType.small(), color = projectColors().text2, modifier = Modifier.testTag("logger-boost-latest"),
        )
    }
    LineChart(
        series = series, title = "Boost: actual and requested", xAxisLabel = "s", yAxisLabel = "mbar",
        modifier = Modifier.fillMaxWidth().height(160.dp).testTag("logger-boost-chart"),
    )
}
