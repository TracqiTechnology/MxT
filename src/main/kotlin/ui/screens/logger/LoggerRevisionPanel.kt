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
import data.logs.LogPulls
import data.logs.LogVerdicts
import data.logs.RevisionLogStore
import data.logs.Tone
import data.model.EcuPlatform
import di.rememberCarLogLibrary
import di.rememberProjectWorkspace
import domain.model.optimizer.PullSegmenter
import domain.port.RecordingSaveStatus
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.revLabel
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.screens.logs.marked
import ui.screens.logs.statusKind
import ui.screens.logs.verdictColor
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import ui.theme.TqTheme

/** What happened to the last recording: nothing yet, saved into a revision, or not saved. */
typealias RecordingSave = RecordingSaveStatus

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
        if (value == value.toLong().toDouble()) value.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, value)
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
    /** Every sample of the running or last recording (or the log opened in the Logger), for the pulls list. */
    pullSamples: List<LogSample>,
    /** The revision the running recording is frozen to; null while nothing records. */
    recordingTarget: Int?,
    minThrottleAngle: Double = 80.0,
    onRetry: () -> Unit,
    onPlotSaved: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = projectColors()
    val logLibrary = rememberCarLogLibrary()
    val wsState by rememberProjectWorkspace().state.collectAsState()
    // A recording goes to the revision that was on the car when it started; before that, to the one on the car now.
    // A car with no BIN revisions yet records directly into its car-level logs folder (UNASSIGNED_REVISION).
    val isUnassigned = recordingTarget == RevisionLogStore.UNASSIGNED_REVISION ||
        (recordingTarget == null && car.revisions.isEmpty())
    val revision = if (isUnassigned) null else {
        recordingTarget?.let { n -> car.revisions.firstOrNull { it.number == n } } ?: logLibrary.onTheCar(car)
    }
    val changes by logLibrary.changes.collectAsState()
    val count = remember(car, revision, isUnassigned, changes) {
        when {
            isUnassigned -> logLibrary.count(car.id, RevisionLogStore.UNASSIGNED_REVISION)
            revision != null -> logLibrary.count(car.id, revision.number)
            else -> 0
        }
    }

    Plate(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), contentPadding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when {
                        isUnassigned -> "Logs go to ${car.name} · $count ${if (count == 1) "log" else "logs"} (no BIN yet)"
                        revision == null -> "No revision is marked as on the car: mark one in Revisions to record logs"
                        else -> "Logs go to ${revLabel(revision.number)} · ${revision.name}" +
                            " · $count ${if (count == 1) "log" else "logs"}"
                    },
                    style = ProjectType.title(), color = c.text, modifier = Modifier.testTag("logger-logs-go-to"),
                )
            }
            EcuLine(car, ecu)

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val (kind, text) = when {
                    status == LoggerStatus.LOGGING -> StatusKind.Recording to "Recording"
                    save is RecordingSaveStatus.Failed -> StatusKind.Bad to (
                        save.revision?.takeIf { it != RevisionLogStore.UNASSIGNED_REVISION }
                            ?.let { "Couldn't save to ${revLabel(it)}: ${save.reason}" }
                            ?: "Couldn't save the recording: ${save.reason}"
                        )
                    save is RecordingSaveStatus.Saved -> StatusKind.Ok to
                        if (save.revision == RevisionLogStore.UNASSIGNED_REVISION) {
                            "Saved as ${save.fileName}"
                        } else {
                            "Saved to ${revLabel(save.revision)} as ${save.fileName}"
                        }
                    status == LoggerStatus.CONNECTED -> StatusKind.Ok to "Connected"
                    status == LoggerStatus.ERROR -> StatusKind.Bad to "Error"
                    status == LoggerStatus.CONNECTING -> StatusKind.Warn to "Connecting"
                    else -> StatusKind.Warn to "Not connected"
                }
                StatusDot(kind)
                Text(text, style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("logger-state"))
                if (save is RecordingSaveStatus.Failed && status != LoggerStatus.LOGGING) {
                    TqOutlineButton("Retry", onRetry, modifier = Modifier.testTag("logger-retry-save"))
                }
                if (save is RecordingSaveStatus.Saved && status != LoggerStatus.LOGGING && onPlotSaved != null) {
                    val logId = if (save.revision == RevisionLogStore.UNASSIGNED_REVISION) {
                        "logs/${save.fileName}"
                    } else {
                        "R${save.revision}/${save.fileName}"
                    }
                    TqOutlineButton(
                        "Plot in Dyno →",
                        onClick = { onPlotSaved(logId) },
                        modifier = Modifier.testTag("logger-plot-saved"),
                    )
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
                PullsList(variables, pullSamples, minThrottleAngle, wsState.logHeaders)
            }
        }
    }
}

/**
 * The ECU the logger definition is for against the car's part number (screens.md section 10). The software version
 * is never checked; a MED17 car logs over UDS, where MxT cannot read the ECU id yet.
 */
@Composable
private fun EcuLine(car: Car, ecu: EcuFile?) {
    val c = projectColors()
    val line: Pair<Tone, String>? = when {
        car.family == EcuPlatform.MED17 -> Tone.WARN to "MxT can't read the ECU id over UDS yet"
        ecu == null -> null
        else -> {
            val part = ecu.partNumber?.takeIf { it.isNotBlank() }
            val onCar = car.partNumber?.takeIf { it.isNotBlank() }
            when {
                part == null -> Tone.WARN to "Not checked: the logger definition names no ECU part number"
                onCar == null -> Tone.WARN to "Not checked: this car has no part number on record"
                part.filterNot { it.isWhitespace() }.equals(onCar.filterNot { it.isWhitespace() }, ignoreCase = true) ->
                    Tone.OK to "Logger definition is for ECU $part, same as this car"
                LogVerdicts.lacksIndexLetters(onCar, part) -> Tone.WARN to LogVerdicts.noIndexLetters(onCar)
                else -> Tone.BAD to "Logger definition is for ECU $part, not this car's ($onCar)"
            }
        }
    }
    line ?: return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusDot(line.first.statusKind(), Modifier.testTag("logger-ecu-line-dot").marked(line.first))
        Text(line.second, style = ProjectType.small(), color = verdictColor(line.first), modifier = Modifier.testTag("logger-ecu-line").marked(line.first))
        if (car.family != EcuPlatform.MED17) {
            Text("software version: not checked", style = ProjectType.small(), color = c.text3, modifier = Modifier.testTag("logger-ecu-sw"))
        }
    }
}

/** "2 good pulls" and the pulls behind it, by the Optimizer's WOT filter and pull rule. */
@Composable
private fun PullsList(
    variables: List<LogVariable>,
    samples: List<LogSample>,
    minThrottle: Double,
    logHeaders: Map<data.contract.Me7LogFileContract.Header, String>,
) {
    val c = projectColors()
    val result = remember(variables, samples.size, samples.lastOrNull()?.timestamp, minThrottle, logHeaders) {
        LogPulls.of(variables, samples, minThrottle, logHeaders)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        when (result) {
            LogPulls.Result.MissingChannels ->
                Text(LogPulls.NEED, style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-pulls-count"))
            is LogPulls.Result.Found -> {
                Text(
                    "${result.good} good ${if (result.good == 1) "pull" else "pulls"}",
                    style = ProjectType.title(), color = c.text, modifier = Modifier.testTag("logger-pulls-count"),
                )
                Text(
                    "${result.pulls.size} ${if (result.pulls.size == 1) "pull" else "pulls"} with the throttle at ${LoggerChannels.format(minThrottle)} % or more",
                    style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("logger-pulls-detail"),
                )
                result.pulls.forEachIndexed { i, p ->
                    Text(
                        "Pull ${i + 1} · ${p.rpmStart.toInt()} to ${p.rpmEnd.toInt()} rpm · ${p.sampleCount} samples · ${p.quality.label()}",
                        style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("logger-pull-${i + 1}"),
                    )
                }
            }
        }
    }
}

private fun PullSegmenter.PullQuality.label() = when (this) {
    PullSegmenter.PullQuality.GOOD -> "Good"
    PullSegmenter.PullQuality.NOISY -> "Noisy"
    PullSegmenter.PullQuality.SHORT -> "Short"
    PullSegmenter.PullQuality.INCOMPLETE -> "Incomplete"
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
            knock == null -> Text("not logged", style = ProjectType.body(), color = c.text3, modifier = Modifier.testTag("logger-tile-knock-value"))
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
