package ui.screens.logs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.logs.FlashVerdict
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogVerdicts
import data.logs.PerLogAnalysis
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.logs.Tone
import data.logs.Verdict
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberCarLogLibrary
import domain.math.map.Map3d
import domain.port.CarLogLibraryRepository
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import ui.components.LocalFileChooser
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableRowDivider
import ui.components.tq.tqFocusRing
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.theme.TqTheme
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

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
    val revDisplay = RevisionLogStore.revisionLabel(log.revision)
    val isUnassigned = log.revision == RevisionLogStore.UNASSIGNED_REVISION
    val lastFlash = f.lastFlash
    val filed = when {
        recorded && isUnassigned -> "Recorded by the Logger (no BIN revision yet)"
        recorded -> "Recorded into $revDisplay by the Logger"
        f.kind == LogKind.DS1_CSV && lastFlash != null ->
            "Filed into $revDisplay by you. Last flash in this log: ${LogPrivacy.show(lastFlash)}"
        else -> "Filed into $revDisplay by you. ${f.kind.source} logs don't say which file was flashed"
    }
    val revisionRow = when (flash) {
        is FlashVerdict.Named -> if (flash.revision == log.revision) {
            LinkedRow(
                "Revision", revDisplay, filed, StatusKind.Ok, "log-linked-revision",
                Verdict(Tone.OK, "Last-flashed file has the name of ${revLabel(flash.revision)}'s file"),
            )
        } else {
            LinkedRow(
                "Revision", revDisplay, filed, StatusKind.Bad, "log-linked-revision",
                Verdict(Tone.BAD, "Filed under $revDisplay, but last-flashed file has the name of ${revLabel(flash.revision)}'s file"),
                valueTone = Tone.BAD,
            )
        }
        FlashVerdict.Unknown -> LinkedRow("Revision", "Unknown", filed, StatusKind.Bad, "log-linked-revision", valueTone = Tone.BAD)
        is FlashVerdict.Several -> LinkedRow(
            "Revision", "Unknown: the name matches ${LogVerdicts.revisionList(flash.revisions)}", filed, StatusKind.Bad,
            "log-linked-revision", valueTone = Tone.BAD,
        )
        null -> LinkedRow("Revision", if (isUnassigned) "None (no BIN)" else revDisplay, filed, if (recorded) StatusKind.Ok else null, "log-linked-revision")
    }
    val rev = car.revisions.firstOrNull { it.number == log.revision }
    val revDefs = car.definitionFor(log.revision)?.definitions ?: car.definitions
    val definition = (revDefs.xdf ?: revDefs.kp ?: revDefs.a2l)?.let { File(it).name }
    val fallbackRev = car.resolvedActiveRevision()?.number ?: 0
    val defProvenance = when {
        definition == null -> "No definition file"
        flash == FlashVerdict.Unknown || isUnassigned -> "Borrowed from ${revLabel(fallbackRev)} for now"
        rev != null -> "The set ${revLabel(log.revision)} was built with"
        else -> "Borrowed from ${revLabel(fallbackRev)} for now"
    }
    return listOf(
        LinkedRow(
            "Car", listOfNotNull(car.name, customerName).joinToString(" · "), carHow,
            if (recorded) StatusKind.Ok else carVerdict?.tone?.statusKind(), "log-linked-car", carVerdict,
        ),
        revisionRow,
        LinkedRow(
            "Definitions",
            defProvenance,
            definition ?: "This car has no definition file on record",
            null,
            "log-linked-definitions",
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
internal fun verdictColor(tone: Tone): Color = TqTheme.colors.let {
    when (tone) {
        Tone.OK -> it.ok
        Tone.BAD -> it.bad
        Tone.WARN -> it.warn
    }
}

internal data class UsedByEntry(
    val key: String,
    val label: String,
    val contribution: String,
    val open: (NavigationState, List<Pair<TableDefinition, Map3d>>) -> Unit,
)

private fun fmtCount(n: Int): String = "%,d".format(Locale.US, n)
private fun rowNoun(n: Int): String = if (n == 1) "row" else "rows"

private fun companionSuffix(others: Int): String = when (others) {
    0 -> ""
    1 -> " · with 1 other log"
    else -> " · with $others other logs"
} + " →"

internal fun formatContribution(
    tool: LogTool,
    log: StoredLog,
    analysis: PerLogAnalysis?,
    missingChannels: List<String>,
    others: Int,
): String {
    val suffix = companionSuffix(others)
    if (analysis == null) {
        return "${fmtCount(log.facts.rows)} ${rowNoun(log.facts.rows)}$suffix"
    }
    val summary = when (tool) {
        LogTool.LDRPID, LogTool.PLSOL, LogTool.OPTIMIZER, LogTool.OPEN_LOOP ->
            "${fmtCount(analysis.wotRows)} WOT ${rowNoun(analysis.wotRows)}"
        LogTool.KFVPDKSD ->
            if (analysis.zeroDutyWotRows > 0) "${fmtCount(analysis.zeroDutyWotRows)} 0 % duty ${rowNoun(analysis.zeroDutyWotRows)}"
            else "${fmtCount(analysis.wotRows)} WOT ${rowNoun(analysis.wotRows)}"
        LogTool.INTAKE_TEMP -> {
            val minIat = analysis.minIntakeTempC
            val maxIat = analysis.maxIntakeTempC
            when {
                "tans" in missingChannels -> "No tans"
                analysis.intakeTempWotRows > 0 && minIat != null && maxIat != null ->
                    "${fmtCount(analysis.intakeTempWotRows)} WOT ${rowNoun(analysis.intakeTempWotRows)} · " +
                        "${minIat.roundToInt()}–${maxIat.roundToInt()} °C"
                else -> "0 WOT rows"
            }
        }
        LogTool.CLOSED_LOOP, LogTool.FKKVS ->
            "${fmtCount(analysis.closedLoopRows)} closed-loop ${rowNoun(analysis.closedLoopRows)}"
        LogTool.FUEL_TRIM ->
            "${fmtCount(analysis.closedLoopRows)} trim ${rowNoun(analysis.closedLoopRows)}" +
                (analysis.trimMapSwitches.singleOrNull()?.let { " · map switch $it" } ?: "")
        LogTool.DUAL_INJECTION, LogTool.SIMULATOR ->
            "${fmtCount(log.facts.rows)} ${rowNoun(log.facts.rows)}"
        LogTool.OPEN_LOOP_AFR ->
            "${fmtCount(log.facts.rows)} wideband ${rowNoun(log.facts.rows)}"
        LogTool.WDKUGDN ->
            if (missingChannels.isNotEmpty()) "No ${missingChannels.first()}"
            else "${fmtCount(analysis.camRows)} cam ${rowNoun(analysis.camRows)}"
        LogTool.KFZW ->
            if (missingChannels.isNotEmpty()) "No knock channels"
            else "${fmtCount(analysis.knockEventRows)} knock of ${fmtCount(analysis.knockRows)} ${rowNoun(analysis.knockRows)}"
    }
    return summary + suffix
}

/** The tools and steps whose current log choice includes [log], with what the log contributed to each. */
internal fun usedByEntries(car: Car, log: StoredLog, logLibrary: CarLogLibraryRepository): List<UsedByEntry> {
    val snapshot = logLibrary.analysisSnapshot(car)
    val analysis = snapshot.perLog[log.id]
    val entries = mutableListOf<UsedByEntry>()

    for (tool in LogTool.entries) {
        if (!tool.appliesTo(car.family)) continue
        val resolved = resolveToolLogs(car, tool, logLibrary)
        if (resolved.logs.any { it.id == log.id }) {
            val others = resolved.logs.size - 1
            val missing = resolved.missingChannelsByLogId[log.id].orEmpty()
            val contribution = formatContribution(tool, log, analysis, missing, others)
            entries += UsedByEntry(
                key = tool.key,
                label = tool.label,
                contribution = contribution,
                open = { nav, tables -> nav.openTool(tool, tables) },
            )
        }
    }

    val workflow = EcuModules.forPlatform(car.family).workflow
    val hasVeModelStep = workflow.calibrationGroups.any { CalibrationStepId.VE_MODEL in it.steps }
    if (hasVeModelStep && LogTool.OPTIMIZER.appliesTo(car.family)) {
        val resolved = resolveToolLogs(car, LogTool.OPTIMIZER, logLibrary, activeStep = CalibrationStepId.VE_MODEL)
        if (resolved.logs.any { it.id == log.id }) {
            val others = resolved.logs.size - 1
            val missing = resolved.missingChannelsByLogId[log.id].orEmpty()
            val contribution = formatContribution(LogTool.OPTIMIZER, log, analysis, missing, others)
            entries += UsedByEntry(
                key = "ve-model",
                label = "VE Model",
                contribution = contribution,
                open = { nav, _ -> nav.openStep(CalibrationStepId.VE_MODEL) },
            )
        }
    }

    return entries
}

/** The tools whose current log choice includes [log]. */
internal fun usedBy(car: Car, log: StoredLog, logLibrary: CarLogLibraryRepository): List<Pair<LogTool, Int>> =
    LogTool.entries.filter { it.appliesTo(car.family) }.mapNotNull { tool ->
        val resolved = resolveToolLogs(car, tool, logLibrary)
        if (resolved.logs.any { it.id == log.id }) tool to (resolved.logs.size - 1) else null
    }

/** Car · Log detail: what the log is linked to, what it contributed to each step, and "Add file as Rev. n". */
@Composable
fun LogDetailScreen(car: Car, logId: String, nav: NavigationState) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val projectRepo = rememberAppProjectRepository()
    val logLibrary = rememberCarLogLibrary()
    val chooser = LocalFileChooser.current
    val calibration by rememberCalibrationRepository().state.collectAsState()
    val customer by projectRepo.openCustomer.collectAsState()
    val changes by logLibrary.changes.collectAsState()
    val log = remember(car, logId, changes) { logLibrary.find(car.id, logId) }
    var raw by remember { mutableStateOf(false) }
    var addRevisionError by remember(car.id, logId) { mutableStateOf<String?>(null) }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val back = log?.revision ?: logId.substringBefore('/').removePrefix("R").toIntOrNull() ?: 0
            TqQuietLink("← Logs", { nav.openCarSection(CarSection.RevisionLogs(back)) }, Modifier.testTag("log-detail-back"))
            if (log == null) {
                Text("This log is no longer in ${car.name}'s folders.", style = typo.bodyMedium, color = colors.text2, modifier = Modifier.testTag("log-detail-missing"))
                return@Column
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = log.name,
                    style = typo.headlineLarge.copy(fontFamily = typo.labelMedium.fontFamily),
                    color = colors.text,
                    modifier = Modifier.testTag("log-detail-title"),
                )
                Text(logLine(log), style = typo.monoNumbers, color = colors.text2, modifier = Modifier.testTag("log-detail-sub"))
                TqLink("Plot log & estimate HP/TQ →", { nav.navigateToPlotter(log.id) }, Modifier.testTag("log-detail-plot"))
            }

            val rows = linkedRows(car, customer?.name, log)
            val isUnknownBin = log.origin != LogOrigin.RECORDED && LogVerdicts.lastFlash(car, log.facts) == FlashVerdict.Unknown
            if (isUnknownBin) {
                val nextRev = (car.revisions.maxOfOrNull { it.number } ?: -1) + 1
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.badFill)
                            .border(1.dp, colors.coral.copy(alpha = 0.4f))
                            .padding(horizontal = 18.dp, vertical = 14.dp)
                            .testTag("log-detail-banner"),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            StatusDot(StatusKind.Bad)
                            Text(
                                text = FlashVerdict.UNKNOWN_BANNER,
                                style = typo.bodyMedium,
                                color = verdictColor(Tone.BAD),
                                modifier = Modifier.testTag("log-detail-banner-text").marked(Tone.BAD),
                            )
                        }
                        TqOutlineButton(
                            text = "Add file as ${revLabel(nextRev)}",
                            onClick = {
                                addRevisionError = null
                                val picked = chooser.open(
                                    title = "Add file as ${revLabel(nextRev)}",
                                    filter = { it.endsWith(".bin", ignoreCase = true) || it.endsWith(".ori", ignoreCase = true) },
                                )
                                if (picked != null) {
                                    try {
                                        val created = projectRepo.importRevision(
                                            carId = car.id,
                                            bin = picked,
                                            name = picked.nameWithoutExtension,
                                            flashedOn = null,
                                            onTheCar = false,
                                            definitionId = car.definitionFor(log.revision)?.id,
                                        )
                                        val updatedCar = projectRepo.openCar.value?.takeIf { it.id == car.id }
                                            ?: projectRepo.cars.value.firstOrNull { it.id == car.id }
                                            ?: car.copy(revisions = car.revisions + created)
                                        val moved = logLibrary.moveToRevision(updatedCar, log.id, created.number)
                                        nav.openCarSection(CarSection.LogDetail(moved.id))
                                    } catch (e: Exception) {
                                        addRevisionError = e.message?.takeIf { it.isNotBlank() }
                                            ?: "Couldn't add file as ${revLabel(nextRev)}"
                                    }
                                }
                            },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("log-detail-add-revision"),
                        )
                    }
                    addRevisionError?.let { err ->
                        Text(
                            text = err,
                            style = typo.bodySmall,
                            color = verdictColor(Tone.BAD),
                            modifier = Modifier.testTag("log-detail-add-revision-error"),
                        )
                    }
                }
            }

            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                    Text("Linked to", style = typo.titleMedium, color = colors.text, modifier = Modifier.padding(bottom = 8.dp))
                    rows.forEach { row ->
                        TqTableRowDivider()
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(row.tag),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Kicker(row.kicker, Modifier.width(112.dp).padding(top = 4.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = row.value,
                                    style = typo.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = row.valueTone?.let { verdictColor(it) } ?: colors.text,
                                    modifier = Modifier.testTag("${row.tag}-value").let { m -> row.valueTone?.let(m::marked) ?: m },
                                )
                                Text(
                                    text = row.how,
                                    style = typo.bodySmall,
                                    color = colors.text2,
                                    modifier = Modifier.testTag("${row.tag}-how"),
                                )
                                row.verdict?.let {
                                    Text(
                                        text = it.text,
                                        style = typo.bodySmall,
                                        color = verdictColor(it.tone),
                                        modifier = Modifier.testTag("${row.tag}-verdict").marked(it.tone),
                                    )
                                }
                            }
                            row.dot?.let {
                                StatusDot(
                                    it,
                                    Modifier.padding(top = 6.dp)
                                        .testTag("${row.tag}-dot")
                                        .let { m -> it.tone()?.let(m::marked) ?: m },
                                )
                            }
                        }
                    }
                }
            }

            val used = remember(car, log, changes) { usedByEntries(car, log, logLibrary) }
            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                    Text("Used by", style = typo.titleMedium, color = colors.text, modifier = Modifier.padding(bottom = 8.dp))
                    if (used.isEmpty()) {
                        TqTableRowDivider()
                        Text(
                            text = "No tool reads this log right now.",
                            style = typo.bodySmall,
                            color = colors.text2,
                            modifier = Modifier.padding(top = 12.dp).testTag("log-used-by-none"),
                        )
                    }
                    used.forEach { entry ->
                        TqTableRowDivider()
                        UsedByRow(
                            entry = entry,
                            onClick = { entry.open(nav, calibration.tables) },
                        )
                    }
                }
            }

            TqLink(
                text = if (raw) "Hide raw header and signals" else "Raw header and signals →",
                onClick = { raw = !raw },
                modifier = Modifier.testTag("log-detail-raw-toggle"),
            )
            if (raw) {
                Plate(Modifier.fillMaxWidth().testTag("log-detail-raw")) {
                    Kicker("Header")
                    Text(
                        log.facts.headerLines.joinToString("\n").ifBlank { "No header lines in this log." },
                        style = typo.monoNumbers, color = colors.text2,
                    )
                    Kicker("Signals (${log.facts.signals.size})", Modifier.padding(top = 12.dp))
                    Text(log.facts.signals.joinToString(", "), style = typo.monoNumbers, color = colors.text2)
                }
            }
        }
    }
}

@Composable
private fun UsedByRow(
    entry: UsedByEntry,
    onClick: () -> Unit,
) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 4.dp)
            .background(if (isHovered) colors.controlHover else Color.Transparent)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 10.dp)
            .testTag("log-used-by-${entry.key}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = entry.label,
            style = typo.bodyLarge,
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = entry.contribution,
            style = typo.labelMedium,
            color = if (isHovered) colors.text else colors.text3,
        )
    }
}
