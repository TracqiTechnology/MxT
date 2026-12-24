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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import data.logs.FlashVerdict
import data.logs.LogKind
import data.logs.LogVerdicts
import data.logs.Tone
import data.logs.Verdict
import data.logs.LogOrigin
import data.logs.StoredLog
import data.project.Car
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCarLogLibrary
import domain.port.CarLogLibraryRepository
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
import ui.theme.TqTheme

/**
 * One line of "Linked to": what is linked, how MxT knows, and a mark only where MxT holds the fact itself or
 * has a rule that checks it. [verdict] is the check's sentence; [valueTone] colours the value itself.
 */
internal data class LinkedRow(
    val kicker: String, val value: String, val how: String, val dot: StatusKind?, val tag: String,
    val verdict: Verdict? = null, val valueTone: Tone? = null,
)

/** The colour a mark has, as the accessibility state of the element that shows it ("lime", "coral", "amber"). */
internal fun Tone.mark(): String = when (this) { Tone.OK -> "lime"; Tone.BAD -> "coral"; Tone.WARN -> "amber" }

internal fun Modifier.marked(tone: Tone): Modifier = semantics { stateDescription = tone.mark() }

internal fun StatusKind.tone(): Tone? = when (this) {
    StatusKind.Ok -> Tone.OK
    StatusKind.Bad -> Tone.BAD
    StatusKind.Warn -> Tone.WARN
    StatusKind.Recording -> null
}

internal fun Tone.statusKind(): StatusKind = when (this) {
    Tone.OK -> StatusKind.Ok
    Tone.BAD -> StatusKind.Bad
    Tone.WARN -> StatusKind.Warn
}

/**
 * What a log is linked to: where it is filed, for a recording of the Logger that MxT made it, and what the
 * file says about its own origin checked against the car (ECU part number; for a DS1 the VIN and the last-flashed
 * file's name against the revisions' file names). A check the log gives nothing to compare leaves no mark.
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
    val carVerdict = if (recorded) null else LogVerdicts.ecu(car, f) ?: LogVerdicts.vin(car, f)
    val flash = if (recorded) null else LogVerdicts.lastFlash(car, f)
    val revLabel = data.logs.RevisionLogStore.revisionLabel(log.revision)
    val isUnassigned = log.revision == data.logs.RevisionLogStore.UNASSIGNED_REVISION
    val lastFlash = f.lastFlash
    val filed = when {
        recorded && isUnassigned -> "Recorded by the Logger (no BIN revision yet)"
        recorded -> "Recorded into $revLabel by the Logger"
        f.kind == LogKind.DS1_CSV && lastFlash != null ->
            "Filed into $revLabel by you. Last flash in this log: ${LogPrivacy.show(lastFlash)}"
        else -> "Filed into $revLabel by you. ${f.kind.source} logs don't say which file was flashed"
    }
    val revisionRow = when (flash) {
        is FlashVerdict.Named -> if (flash.revision == log.revision) {
            LinkedRow(
                "Revision", revLabel, filed, StatusKind.Ok, "log-linked-revision",
                Verdict(Tone.OK, "Last-flashed file has the name of ${revLabel(flash.revision)}'s file"),
            )
        } else {
            LinkedRow(
                "Revision", revLabel, filed, StatusKind.Bad, "log-linked-revision",
                Verdict(Tone.BAD, "Filed under $revLabel, but last-flashed file has the name of ${revLabel(flash.revision)}'s file"),
                valueTone = Tone.BAD,
            )
        }
        FlashVerdict.Unknown -> LinkedRow("Revision", "Unknown", filed, StatusKind.Bad, "log-linked-revision", valueTone = Tone.BAD)
        is FlashVerdict.Several -> LinkedRow(
            "Revision", "Unknown: the name matches ${LogVerdicts.revisionList(flash.revisions)}", filed, StatusKind.Bad,
            "log-linked-revision", valueTone = Tone.BAD,
        )
        null -> LinkedRow("Revision", if (isUnassigned) "None (no BIN)" else revLabel, filed, if (recorded) StatusKind.Ok else null, "log-linked-revision")
    }
    val revDefs = car.definitionFor(log.revision)?.definitions ?: car.definitions
    val definition = (revDefs.xdf ?: revDefs.kp ?: revDefs.a2l)?.let { File(it).name }
    return listOf(
        LinkedRow(
            "Car", listOfNotNull(car.name, customerName).joinToString(" · "), carHow,
            if (recorded) StatusKind.Ok else carVerdict?.tone?.statusKind(), "log-linked-car", carVerdict,
        ),
        revisionRow,
        LinkedRow(
            "Definitions", "This car's definitions",
            definition ?: "This car has no definition file on record",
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

/** The colour of a verdict's sentence: lime for a match, coral for a mismatch, amber for "not checked". */
@Composable
internal fun verdictColor(tone: Tone): androidx.compose.ui.graphics.Color = TqTheme.colors.let {
    when (tone) {
        Tone.OK -> it.lime
        Tone.BAD -> projectColors().bad
        Tone.WARN -> it.amber
    }
}

/** The tools whose current log choice includes [log]. */
internal fun usedBy(car: Car, log: StoredLog, logLibrary: CarLogLibraryRepository): List<Pair<LogTool, Int>> =
    LogTool.entries.filter { it.appliesTo(car.family) }.mapNotNull { tool ->
        val resolved = resolveToolLogs(car, tool, logLibrary)
        if (resolved.logs.any { it.id == log.id }) tool to (resolved.logs.size - 1) else null
    }

/** Car · Log detail (screens.md section 9, minus what needs matching rules MxT does not have). */
@Composable
fun LogDetailScreen(car: Car, logId: String, nav: NavigationState) {
    val c = projectColors()
    val projectRepo = rememberAppProjectRepository()
    val logLibrary = rememberCarLogLibrary()
    val customer by projectRepo.openCustomer.collectAsState()
    val changes by logLibrary.changes.collectAsState()
    val log = remember(car, logId, changes) { logLibrary.find(car.id, logId) }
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(log.name, style = ProjectType.h1().copy(fontFamily = ProjectType.mono().fontFamily), color = c.text, modifier = Modifier.testTag("log-detail-title"))
                Text(logLine(log), style = ProjectType.mono(), color = c.text2, modifier = Modifier.testTag("log-detail-sub"))
                LinkText("Plot log & estimate HP/TQ →", { nav.navigateToPlotter(log.id) }, Modifier.testTag("log-detail-plot"))
            }

            val rows = linkedRows(car, customer?.name, log)
            if (log.origin != LogOrigin.RECORDED && LogVerdicts.lastFlash(car, log.facts) == FlashVerdict.Unknown) {
                Row(Modifier.testTag("log-detail-banner"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(StatusKind.Bad)
                    Text(FlashVerdict.UNKNOWN_BANNER, style = ProjectType.body(), color = verdictColor(Tone.BAD), modifier = Modifier.testTag("log-detail-banner-text").marked(Tone.BAD))
                }
            }

            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Linked to", style = ProjectType.title(), color = c.text)
                    rows.forEach { row ->
                        TqTableRowDivider()
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag(row.tag), verticalAlignment = Alignment.Top) {
                            Kicker(row.kicker, Modifier.width(112.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.value, style = ProjectType.body(), color = row.valueTone?.let { verdictColor(it) } ?: c.text, modifier = Modifier.testTag("${row.tag}-value").let { m -> row.valueTone?.let(m::marked) ?: m })
                                Text(row.how, style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("${row.tag}-how"))
                                row.verdict?.let {
                                    Text(it.text, style = ProjectType.small(), color = verdictColor(it.tone), modifier = Modifier.testTag("${row.tag}-verdict").marked(it.tone))
                                }
                            }
                            row.dot?.let { StatusDot(it, Modifier.padding(top = 6.dp).testTag("${row.tag}-dot").let { m -> it.tone()?.let(m::marked) ?: m }) }
                        }
                    }
                }
            }

            val used = remember(car, log, changes) { usedBy(car, log, logLibrary) }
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
                            when (val sec = tool.section()) {
                                CarSection.Calibration -> tool.calibrationTab()?.let {
                                    if (tool == LogTool.KFZW) nav.optimalTimingShown = false
                                    nav.navigateToCalibration(it)
                                }
                                CarSection.Optimizer -> nav.navigateToOptimizer()
                                else -> nav.openCarSection(sec)
                            }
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
