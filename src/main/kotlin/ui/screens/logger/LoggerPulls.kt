package ui.screens.logger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract.Header
import data.logger.LogSample
import data.logger.LogVariable
import data.logs.LogPulls
import data.parser.med17log.Med17LogParser
import domain.model.optimizer.PullSegmenter
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqTableRowDivider
import ui.theme.TqTheme

/** The pull still being driven: where it started and the gear now. */
private data class RunningPull(val fromRpm: Int, val gear: Int?, val replaces: PullSegmenter.WotPull?)

/**
 * The samples at the end of [samples] with the throttle still at [minThrottle] or more are the pull being driven.
 * Which of them belong to it is [LogPulls]' own answer: its last pull when that ends on the newest sample, else
 * whatever follows its last pull, which is still too short to count.
 */
private fun runningPull(
    variables: List<LogVariable>,
    samples: List<LogSample>,
    minThrottle: Double,
    logHeaders: Map<Header, String>,
    all: List<PullSegmenter.WotPull>,
): RunningPull? {
    fun find(names: List<String>): LogVariable? = names.distinct().firstNotNullOfOrNull { n ->
        variables.firstOrNull { it.name.equals(n, ignoreCase = true) || Med17LogParser.extractSignalName(it.name).equals(n, ignoreCase = true) }
    }
    fun configured(header: Header) = logHeaders[header] ?: header.defaultHeader
    val throttle = find(listOf(configured(Header.THROTTLE_PLATE_ANGLE_HEADER), LogPulls.THROTTLE)) ?: return null
    val rpm = find(listOf(configured(Header.RPM_COLUMN_HEADER)) + LogPulls.RPM) ?: return null
    val gear = find(gearHeaders(logHeaders))

    val run = samples.takeLastWhile { (it.values.getOrNull(throttle.index) ?: return@takeLastWhile false) >= minThrottle }
    if (run.isEmpty()) return null
    val inRun = (LogPulls.of(variables, run, minThrottle, logHeaders) as? LogPulls.Result.Found)?.pulls.orEmpty()
    val last = inRun.lastOrNull()
    val current = last?.takeIf { it.endIdx == run.lastIndex }
    val from = current?.rpmStart
        ?: run.getOrNull(last?.let { it.endIdx + 1 } ?: 0)?.values?.getOrNull(rpm.index)
        ?: return null
    val gearNow = gear?.let { run.last().values.getOrNull(it.index) }?.toInt()?.takeIf { it > 0 }
    // The current pull is also the last of the whole log's: it gets one row, not two.
    return RunningPull(from.toInt(), gearNow, current?.let { all.lastOrNull() })
}

/** "Pulls in this log": the pulls by the Optimizer's WOT filter and pull rule, the running one last. */
@Composable
internal fun PullsPlate(
    variables: List<LogVariable>,
    samples: List<LogSample>,
    minThrottle: Double,
    logHeaders: Map<Header, String>,
    recording: Boolean,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val newest = samples.lastOrNull()?.timestamp
    val result = remember(variables, samples.size, newest, minThrottle, logHeaders) {
        LogPulls.of(variables, samples, minThrottle, logHeaders)
    }
    Plate(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Pulls in this log", style = type.titleMedium, color = colors.text)
            when (result) {
                LogPulls.Result.MissingChannels ->
                    Text(LogPulls.NEED, style = type.bodyMedium, color = colors.text3, modifier = Modifier.testTag("logger-pulls-count"))
                is LogPulls.Result.Found -> {
                    Text(
                        goodPulls(result.good),
                        style = type.bodyMedium, color = colors.text, modifier = Modifier.testTag("logger-pulls-count"),
                    )
                    Text(
                        "${result.pulls.size} ${if (result.pulls.size == 1) "pull" else "pulls"} with the throttle at ${LoggerChannels.format(minThrottle)} % or more",
                        style = type.bodySmall, color = colors.text2, modifier = Modifier.testTag("logger-pulls-detail"),
                    )
                    val running = if (recording) {
                        remember(variables, samples.size, newest, minThrottle, logHeaders) {
                            runningPull(variables, samples, minThrottle, logHeaders, result.pulls)
                        }
                    } else null
                    val done = if (running?.replaces != null) result.pulls.dropLast(1) else result.pulls
                    done.forEachIndexed { i, p ->
                        PullRow(
                            number = i + 1,
                            gear = p.gear,
                            range = "${LoggerChannels.grouped(p.rpmStart.toInt())} – ${LoggerChannels.grouped(p.rpmEnd.toInt())} rpm",
                            samples = "${LoggerChannels.grouped(p.sampleCount)} samples",
                            state = p.quality.label(),
                            dot = p.quality.dot(),
                            tag = "logger-pull-${i + 1}",
                        )
                    }
                    running?.let {
                        PullRow(
                            number = done.size + 1,
                            gear = it.gear,
                            range = "${LoggerChannels.grouped(it.fromRpm)} rpm → now",
                            samples = null,
                            state = "Recording",
                            dot = StatusKind.Recording,
                            tag = "logger-pull-recording",
                        )
                    }
                }
            }
        }
    }
}

internal fun goodPulls(count: Int): String = "$count good ${if (count == 1) "pull" else "pulls"}"

@Composable
private fun PullRow(number: Int, gear: Int?, range: String, samples: String?, state: String, dot: StatusKind, tag: String) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    TqTableRowDivider()
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("$number", style = type.monoNumbers, color = colors.text3, modifier = Modifier.width(24.dp))
        val gearText = gear?.takeIf { it > 0 }?.let { "${LoggerChannels.ordinal(it)} gear" }
        if (gearText != null) Text(gearText, style = type.bodyMedium, color = colors.text, modifier = Modifier.width(72.dp))
        else androidx.compose.foundation.layout.Spacer(Modifier.width(72.dp))
        Text(range, style = type.monoNumbers, color = colors.text, modifier = Modifier.weight(1f))
        samples?.let { Text(it, style = type.bodySmall, color = colors.text2) }
        StatusDot(dot)
        Text(state, style = type.bodySmall, color = colors.text2)
    }
}

private fun PullSegmenter.PullQuality.label() = when (this) {
    PullSegmenter.PullQuality.GOOD -> "Good"
    PullSegmenter.PullQuality.NOISY -> "Noisy"
    PullSegmenter.PullQuality.SHORT -> "Short"
    PullSegmenter.PullQuality.INCOMPLETE -> "Incomplete"
}

private fun PullSegmenter.PullQuality.dot() = when (this) {
    PullSegmenter.PullQuality.GOOD -> StatusKind.Ok
    PullSegmenter.PullQuality.NOISY, PullSegmenter.PullQuality.SHORT, PullSegmenter.PullQuality.INCOMPLETE -> StatusKind.Warn
}
