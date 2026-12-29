package ui.screens.maf

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.logs.StoredLog
import data.project.revLabel
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatch
import domain.model.openloopfueling.align.OpenLoopLogMatches
import ui.screens.projects.LinkText
import ui.components.tq.TqTableCell
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.roundToLong

/** A log bar behind the name of the logs it holds: two bars both reading "3 logs from Rev. 0" look the same. */
@Composable
internal fun SourceBar(source: String, logs: ToolLogs, fileNames: List<String>, fileTag: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // With no logs the bar's own words already name Zeitronix.
        Box(Modifier.width(96.dp).alignByBaseline()) {
            if (source !in logs.label) ui.components.tq.Kicker(source)
        }
        Column(Modifier.weight(1f).alignByBaseline(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToolLogsBar(logs = logs, facts = null)
            LoadedFile(fileNames, fileTag)
        }
    }
}

/** Names the file when a bar reads just one; with more, the bar's count says enough. */
@Composable
internal fun LoadedFile(names: List<String>, tag: String) {
    val name = names.singleOrNull() ?: return
    Text(name, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3, modifier = Modifier.testTag(tag))
}

/** One line per ME7 log: its open-loop pulls and the Zeitronix logs recorded with it. */
@Composable
internal fun LogMatches(matches: OpenLoopLogMatches, onAlign: (LogPairKey) -> Unit) {
    if (matches.logs.isEmpty()) return
    val tq = TqTheme.colors
    Column(
        Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        matches.logs.forEachIndexed { i, log ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    log.describe(),
                    style = TqTheme.typography.bodySmall,
                    color = when {
                        log.measuredPulls > 0 -> tq.ok
                        log.openLoopPulls > 0 && log.widebands.isNotEmpty() -> tq.bad
                        else -> tq.text2
                    },
                    modifier = Modifier.weight(1f, fill = false).testTag("ol-match-$i"),
                )
                log.widebands.firstOrNull()?.let {
                    LinkText(
                        "Align", { onAlign(LogPairKey(log.id, it.id)) },
                        Modifier.testTag("ol-match-align-$i").semantics { role = Role.Button; contentDescription = "Align ${log.name}" },
                    )
                }
            }
        }
    }
}

internal fun OpenLoopLogMatch.describe(): String {
    val pulls = if (openLoopPulls == 1) "1 open-loop pull" else "$openLoopPulls open-loop pulls"
    return "$name: " + when {
        openLoopPulls == 0 -> "no open-loop pulls"
        hasOwnWideband -> "$measuredPulls of $pulls measured by its own wideband"
        measuredPulls > 0 -> "$measuredPulls of $pulls measured by ${measuredBy.joinToString(" and ")}"
        aligned.isNotEmpty() -> "$pulls, none of them in ${aligned.joinToString(" or ") { it.name }}"
        widebands.isNotEmpty() -> "$pulls, no matching Zeitronix log. " + widebands.first().let {
            "${it.name}: ${(it.alignment as LogAlignment.Refused).text}."
        }
        else -> pulls
    }
}

@Composable
internal fun LogSummaryRow(log: StoredLog) {
    val duration = log.facts.durationSeconds?.let { seconds ->
        val total = seconds.roundToLong().coerceAtLeast(0L)
        String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
    } ?: "—"
    val rows = if (log.facts.rows > 0) String.format(Locale.ROOT, "%,d", log.facts.rows) else "—"
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TqTableCell(revLabel(log.revision), modifier = Modifier.width(128.dp))
        TqTableCell(log.name, modifier = Modifier.weight(1f))
        TqTableCell(duration, modifier = Modifier.width(128.dp), numeric = true)
        TqTableCell(rows, modifier = Modifier.width(96.dp), numeric = true)
    }
}
