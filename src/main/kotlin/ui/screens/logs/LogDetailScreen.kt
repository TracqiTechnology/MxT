package ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.ProjectAccess
import data.logs.StoredLog
import data.project.Car
import data.project.CurrentProject
import java.io.File
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqTableRowDivider
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.projects.LinkText
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors

/** One line of "Linked to": what is linked, how MxT knows, and a dot only where MxT recorded the fact itself. */
internal data class LinkedRow(val kicker: String, val value: String, val how: String, val dot: StatusKind?, val tag: String)

/**
 * What a log is linked to, from facts MxT holds: where the log is filed and, for a recording of the Logger,
 * that MxT itself made it. What the file says about its own origin (ECU id, VIN, last-flashed file) is shown as
 * written, with no verdict: MxT has no rule yet that decides a match.
 */
internal fun linkedRows(car: Car, customerName: String?, log: StoredLog): List<LinkedRow> {
    val recorded = log.origin == LogOrigin.RECORDED
    val f = log.facts
    val carHow = when {
        recorded -> "Recorded by MxT's Logger on this car"
        else -> {
            val carried = when (f.kind) {
                LogKind.ME7LOGGER_CSV -> listOfNotNull(
                    f.partNumber?.let { "ECU $it" }, f.swVersion?.let { "SW $it" },
                ).joinToString(" · ").ifEmpty { null }?.let { "$it in this log" }
                LogKind.DS1_CSV -> f.vin?.let { "VIN ${LogPrivacy.show(it)} in this log" }
                else -> null
            } ?: "This log carries no VIN or ECU id"
            (if (log.origin == LogOrigin.IMPORTED) "Imported into this car by you. " else "Found in this car's folder. ") + carried
        }
    }
    val revisionHow = when {
        recorded -> "Recorded into R${log.revision} by the Logger"
        f.kind == LogKind.DS1_CSV && f.lastFlash != null ->
            "Filed into R${log.revision} by you. Last flash in this log: ${LogPrivacy.show(f.lastFlash)}"
        else -> "Filed into R${log.revision} by you. ${f.kind.source} logs don't say which file was flashed"
    }
    val definition = (car.definitions.xdf ?: car.definitions.kp ?: car.definitions.a2l)?.let { File(it).name }
    return listOf(
        LinkedRow("Car", listOfNotNull(car.name, customerName).joinToString(" · "), carHow, if (recorded) StatusKind.Ok else null, "log-linked-car"),
        LinkedRow("Revision", "R${log.revision}", revisionHow, if (recorded) StatusKind.Ok else null, "log-linked-revision"),
        LinkedRow(
            "Definitions", definition ?: "Not recorded for R${log.revision}",
            if (definition != null) "The car's current set. MxT doesn't record which set R${log.revision} was built with"
            else "This car has no definition file on record",
            null, "log-linked-definitions",
        ),
    )
}

/**
 * Set by the screenshot harness only, so that the images of a private log show no VIN and no flash file name;
 * the app never sets it and shows both as the log states them.
 */
object LogPrivacy {
    @Volatile var maskPrivateValues: Boolean = false

    fun show(value: String): String = if (maskPrivateValues) "•".repeat(value.length.coerceIn(6, 17)) else value
}

/** The tools whose current log choice includes [log]. */
internal fun usedBy(car: Car, log: StoredLog): List<Pair<LogTool, Int>> =
    LogTool.entries.filter { it.appliesTo(car.family) }.mapNotNull { tool ->
        val resolved = resolveToolLogs(car, tool)
        if (resolved.logs.any { it.id == log.id }) tool to (resolved.logs.size - 1) else null
    }

/** Car · Log detail (screens.md section 9, minus what needs matching rules MxT does not have). */
@Composable
fun LogDetailScreen(car: Car, logId: String, nav: NavigationState) {
    val c = projectColors()
    val customer by CurrentProject.customer.collectAsState()
    val store = ProjectAccess.logs()
    val changes by store.changes.collectAsState()
    val log = remember(car, logId, changes) { store.find(car.id, logId) }
    var raw by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val back = log?.revision ?: logId.substringBefore('/').removePrefix("R").toIntOrNull() ?: 0
            LinkText("← Logs", { nav.openCarSection(CarSection.RevisionLogs(back)) }, Modifier.testTag("log-detail-back"))
            if (log == null) {
                Text("This log is no longer in ${car.name}'s folders.", style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("log-detail-missing"))
                return@Column
            }
            Column {
                Text(log.name, style = ProjectType.h1().copy(fontFamily = ProjectType.mono().fontFamily), color = c.text, modifier = Modifier.testTag("log-detail-title"))
                Text(logLine(log), style = ProjectType.mono(), color = c.text2, modifier = Modifier.testTag("log-detail-sub"))
            }

            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Linked to", style = ProjectType.title(), color = c.text)
                    linkedRows(car, customer?.name, log).forEach { row ->
                        TqTableRowDivider()
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag(row.tag), verticalAlignment = Alignment.Top) {
                            Kicker(row.kicker, Modifier.width(112.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.value, style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("${row.tag}-value"))
                                Text(row.how, style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("${row.tag}-how"))
                            }
                            row.dot?.let { StatusDot(it, Modifier.padding(top = 6.dp).testTag("${row.tag}-dot")) }
                        }
                    }
                }
            }

            val used = remember(car, log, changes) { usedBy(car, log) }
            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Used by", style = ProjectType.title(), color = c.text)
                    if (used.isEmpty()) {
                        Text("No tool reads this log right now.", style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("log-used-by-none"))
                    }
                    used.forEach { (tool, others) ->
                        TqTableRowDivider()
                        val text = tool.label + when (others) {
                            0 -> ""
                            1 -> " — with 1 other log"
                            else -> " — with $others other logs"
                        } + " →"
                        LinkText(text, {
                            tool.calibrationTab()?.let { nav.navigateToCalibration(it) } ?: nav.navigateToOptimizer()
                        }, Modifier.padding(vertical = 6.dp).testTag("log-used-by-${tool.key}"))
                    }
                }
            }

            LinkText(
                if (raw) "Hide raw header and signals" else "Raw header and signals →", { raw = !raw },
                Modifier.testTag("log-detail-raw-toggle"),
            )
            if (raw) {
                Plate(Modifier.fillMaxWidth().testTag("log-detail-raw")) {
                    Kicker("Header")
                    Text(
                        log.facts.headerLines.joinToString("\n").ifBlank { "No header lines in this log." },
                        style = ProjectType.mono(), color = c.text2,
                    )
                    Kicker("Signals (${log.facts.signals.size})", Modifier.padding(top = 12.dp))
                    Text(log.facts.signals.joinToString(", "), style = ProjectType.mono(), color = c.text2)
                }
            }
        }
    }
}
