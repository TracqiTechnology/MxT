package ui.screens.openloop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatch
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.parseDecimalOrNull
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import ui.theme.chartRed
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** "RPM within 41 rpm over 8:00" or why the pair is refused. */
internal fun LogAlignment.describe(): String = when (this) {
    is LogAlignment.Aligned -> {
        val seconds = overlapSeconds.roundToLong()
        "RPM within ${rpmDifference.roundToLong()} rpm over %d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
    }
    is LogAlignment.Refused -> "Refused: $text"
}

/** The seconds shown on either side of a pull. */
private const val PULL_MARGIN_SECONDS = 4.0
private const val MAX_CHART_POINTS = 2000

private fun shiftText(seconds: Double): String =
    "%.2f".format(Locale.ROOT, if (abs(seconds) < 0.005) 0.0 else seconds)

/**
 * The engine speed of an ME7 log and of a wideband log on one time axis, and the shift between their clocks. The
 * wideband log follows every change at once, and so does the correction.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OpenLoopAlignmentTab(
    state: OpenLoopUiState,
    selected: LogPairKey?,
    onSelect: (LogPairKey) -> Unit,
    onOffset: (LogPairKey, Double?) -> Unit,
    /** The logs in use and what is wrong with them, shown while there is no pair. */
    logs: @Composable () -> Unit,
) {
    val comparable = state.matches.logs.filter { it.widebands.isNotEmpty() }
    val key = selected?.takeIf { s -> comparable.any { m -> m.id == s.me7Id && m.widebands.any { it.id == s.widebandId } } }
        ?: comparable.firstOrNull()?.let { LogPairKey(it.id, it.widebands.first().id) }
    val view = remember(state, key) { key?.let { OpenLoopUiMapper.mapAlignment(state, it) } }
    if (key == null || view == null) {
        Plate(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (state.readingLogs) "Matching the logs…" else "An ME7 log with open-loop pulls and a Zeitronix log are needed.",
                    color = TqTheme.colors.text3,
                    modifier = Modifier.testTag("ol-align-empty"),
                )
                logs()
            }
        }
        return
    }
    // The logs are listed best fit first, and a shift changes the fit: the pair being shifted stays the one shown.
    val shift = { pair: LogPairKey, offset: Double? -> onSelect(pair); onOffset(pair, offset) }

    var window by remember(key) { mutableStateOf(0) }
    val shown = view.pulls.getOrNull(window - 1)?.let { (from, to) -> from - PULL_MARGIN_SECONDS to to + PULL_MARGIN_SECONDS }
    val tq = TqTheme.colors
    val series = remember(view, shown, tq) {
        listOf(
            ChartSeries("ME7", view.me7Rpm.inWindow(shown), tq.violet),
            ChartSeries("Zeitronix", view.widebandRpm.inWindow(shown), tq.chartRed),
        )
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Plate(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.Start,
                ) {
                    TqSegmented(
                        options = (0..view.pulls.size).toList(),
                        selected = window.coerceAtMost(view.pulls.size),
                        onSelect = { window = it },
                        label = { if (it == 0) "Whole log" else "Pull $it" },
                        optionTag = { "ol-align-window-$it" },
                    )
                }
                Box(modifier = Modifier.fillMaxWidth().height(340.dp)) {
                    LineChart(series = series, xAxisLabel = "ME7 log time (s)", yAxisLabel = "RPM")
                }
            }
        }
        Plate(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val match = comparable.first { it.id == key.me7Id }
                    LogPicker("ME7 log", comparable.map { it.id to it.name }, key.me7Id, "ol-align-me7") { id ->
                        onSelect(LogPairKey(id, comparable.first { it.id == id }.bestWideband(key.widebandId)))
                    }
                    LogPicker("Zeitronix log", match.widebands.map { it.id to it.name }, key.widebandId, "ol-align-wideband") { id ->
                        onSelect(key.copy(widebandId = id))
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    ShiftControls(view, shift)
                    Text(
                        view.alignment.describe(),
                        style = TqTheme.typography.bodyMedium,
                        color = if (view.alignment is LogAlignment.Aligned) tq.ok else tq.bad,
                        modifier = Modifier.testTag("ol-align-status"),
                    )
                }
            }
        }
    }
}

/** The log's own best match, unless [current] is one of the logs that match it too. */
private fun OpenLoopLogMatch.bestWideband(current: String): String =
    aligned.firstOrNull { it.id == current }?.id ?: widebands.first().id

@Composable
private fun ShiftControls(view: OpenLoopAlignmentView, onOffset: (LogPairKey, Double?) -> Unit) {
    val manual = (view.alignment as? LogAlignment.Aligned)?.manual
    var text by remember(view.key) { mutableStateOf(shiftText(view.shiftSeconds)) }
    // What the user types stays as typed; a step, Automatic or a new automatic match replaces it.
    LaunchedEffect(view.key, view.shiftSeconds) {
        val typed = text.parseDecimalOrNull()
        if (typed == null || abs(typed - view.shiftSeconds) >= 0.005) text = shiftText(view.shiftSeconds)
    }
    Text("Shift Zeitronix by", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
    for (step in listOf(-1.0, -0.1)) StepButton(step, view, onOffset)
    TqPillField(
        value = text,
        onValueChange = { typed ->
            text = typed
            typed.parseDecimalOrNull()?.takeIf { it.isFinite() }?.let { onOffset(view.key, view.clockOffsetSeconds + it) }
        },
        modifier = Modifier.width(110.dp).testTag("ol-align-shift").semantics { contentDescription = "Shift Zeitronix by, in seconds" },
        trailing = { Text("s", color = TqTheme.colors.text3) },
    )
    if (text.isNotBlank() && text.trim() != "-" && text.parseDecimalOrNull() == null) {
        Text("Not a number", style = TqTheme.typography.bodySmall, color = TqTheme.colors.bad, modifier = Modifier.testTag("ol-align-shift-error"))
    }
    for (step in listOf(0.1, 1.0)) StepButton(step, view, onOffset)
    TqOutlineButton(
        "Automatic", { onOffset(view.key, null) }, small = true,
        enabled = manual != false,
        modifier = Modifier.testTag("ol-align-auto"),
    )
}

@Composable
private fun StepButton(step: Double, view: OpenLoopAlignmentView, onOffset: (LogPairKey, Double?) -> Unit) {
    val label = (if (step < 0) "−" else "+") + (if (abs(step) < 1) "0.1" else "1") + " s"
    TqOutlineButton(label, { onOffset(view.key, view.offsetSeconds + step) }, small = true, modifier = Modifier.testTag("ol-align-step$step"))
}

@Composable
private fun LogPicker(label: String, options: List<Pair<String, String>>, selected: String, tag: String, onSelect: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$label:", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
        val current = options.first { it.first == selected }
        if (options.size == 1) {
            Text(current.second, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text, modifier = Modifier.testTag(tag))
        } else {
            // Wrap TqPicker in a Box because TqPicker applies its modifier directly to the inner trigger pill.
            Box {
                TqPicker(
                    options = options,
                    selected = current,
                    onSelect = { onSelect(it.first) },
                    label = { it.second },
                    size = TqButtonSize.SMALL,
                    optionTag = { "$tag-${it.second}" },
                    modifier = Modifier.testTag(tag),
                )
            }
        }
    }
}

/** The points in [window] (all of them without one), thinned to what a chart can show. */
private fun List<Pair<Double, Double>>.inWindow(window: Pair<Double, Double>?): List<Pair<Double, Double>> {
    val inside = if (window == null) this else filter { it.first in window.first..window.second }
    val stride = (inside.size + MAX_CHART_POINTS - 1) / MAX_CHART_POINTS
    return if (stride <= 1) inside else inside.filterIndexed { i, _ -> i % stride == 0 }
}
