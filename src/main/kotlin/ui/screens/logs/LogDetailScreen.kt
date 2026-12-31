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
import androidx.compose.runtime.produceState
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
import data.logs.LogChannelCheck
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogVerdicts
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.logs.fkkvsDraftInput
import data.logs.Tone
import data.logs.Verdict
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.revLabel
import di.LocalMxTKoin
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberProjectWorkspace
import di.rememberCarLogLibrary
import domain.math.map.Map3d
import domain.model.ldrpid.LdrpidCalculator
import domain.port.CarLogLibraryRepository
import domain.port.DispatcherProvider
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.LocalCarCheck
import ui.navigation.groupOf
import ui.navigation.offeredSteps
import ecu.registry.EcuModules
import kotlinx.coroutines.withContext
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
import ui.screens.maf.rememberMafDraftFuelDiffers
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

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
    val entry = car.definitionFor(log.revision)
    val revDefs = entry?.definitions ?: car.definitions
    val definition = (revDefs.xdf ?: revDefs.kp ?: revDefs.a2l)?.let { File(it).name }
    // The revision whose own definitions these are: the one the log is filed under, else, where that one has none
    // and takes the car's, the nearest one bound to the same entry.
    val bound = car.revisions.filter { entry != null && it.definitionId == entry.id }
    val owner = rev?.takeIf { it in bound }
        ?: bound.filter { it.number < log.revision }.maxByOrNull { it.number }
        ?: bound.minByOrNull { it.number }
    val defProvenance = when {
        definition == null -> "No definition file"
        owner == null -> "This car's definitions"
        owner.number == log.revision && flash != FlashVerdict.Unknown -> "The set ${revLabel(owner.number)} was built with"
        else -> "Borrowed from ${revLabel(owner.number)} for now"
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

/**
 * The WOT rows of [log] as [tool]'s own page counts them: the same parser and the same filter. Null for a tool
 * whose page shows no such count, and for a file that parser cannot read.
 */
internal fun wotRows(car: Car, tool: LogTool, log: StoredLog, settings: ConfigurationProfile?): Int? = runCatching {
    val adapter = EcuModules.forPlatform(car.family).logs
    val headers = LogChannelCheck.headerConfigFor(settings)
    when (tool) {
        LogTool.LDRPID -> {
            val minThrottle = settings?.optimizer?.minThrottleAngle ?: 80.0
            val values = adapter.parseLdrpidLogs(
                listOf(log.file), log.name, headers = headers, minThrottleAngle = minThrottle
            ).me7FormatValues
            // One rpm row takes every sample, so the sum is the page's "WOT rows".
            LdrpidCalculator.analyzeLogDiagnostics(values, arrayOf(0.0), minThrottleAngle = minThrottle)
                .takeIf { it.isNotEmpty() }?.sumOf { it.sampleCount }
        }
        else -> null
    }
}.getOrNull()

/** What [log] gave [tool]: the channel it lacks, else the tool's WOT rows, else only how many rows were read. */
internal fun formatContribution(
    tool: LogTool,
    log: StoredLog,
    wotRows: Int?,
    missingChannels: List<String>,
    others: Int,
): String {
    // tans is used where logged; every other flagged channel is one the tool's reader cannot do without.
    val lacking = missingChannels.firstOrNull { it != "tans" }
    val summary = when {
        tool == LogTool.KFZW && "dwkrz" in missingChannels -> "No knock channels"
        tool == LogTool.INTAKE_TEMP && "tans" in missingChannels -> "No tans"
        lacking != null -> "No $lacking"
        wotRows != null -> "${fmtCount(wotRows)} WOT ${rowNoun(wotRows)}"
        else -> "${fmtCount(log.facts.rows)} ${rowNoun(log.facts.rows)} read"
    }
    return summary + companionSuffix(others)
}

/** FKKVS's answer on the open draft, from the rule its page applies. */
@Composable
private fun rememberFkkvsDraftFuelDiffers(): Boolean {
    val workspace by rememberProjectWorkspace().state.collectAsState()
    val repository = rememberCalibrationRepository()
    val calibration by repository.state.collectAsState()
    return remember(workspace, calibration) { fkkvsDraftInput(workspace, repository)?.fuelDiffers() == true }
}

/** The tools whose current log choice includes [log], with what the log contributed to each. */
internal fun usedByEntries(
    car: Car,
    log: StoredLog,
    logLibrary: CarLogLibraryRepository,
    tables: List<Pair<TableDefinition, Map3d>>,
    wotRows: Map<LogTool, Int> = emptyMap(),
    hiddenSteps: Set<CalibrationStepId> = emptySet(),
    /** Each tool's page has its own answer on which draft leaves its automatic logs out. */
    draftFuelDiffers: (LogTool) -> Boolean = { false },
): List<UsedByEntry> = LogTool.entries.filter { it.appliesTo(car.family) }.mapNotNull { tool ->
    val workflow = EcuModules.forPlatform(car.family).workflow
    val step = tool.destinationStep(car.family, tables)
    if (step != null) {
        val group = workflow.groupOf(step) ?: return@mapNotNull null
        if (step !in workflow.offeredSteps(group, tables, hiddenSteps)) return@mapNotNull null
    }
    val resolved = resolveToolLogs(car, tool, logLibrary, draftFuelDiffers = draftFuelDiffers(tool))
    if (resolved.logs.none { it.id == log.id }) return@mapNotNull null
    val missing = resolved.missingChannelsByLogId[log.id].orEmpty()
    UsedByEntry(
        key = tool.key,
        label = tool.labelFor(car.family, tables),
        contribution = formatContribution(tool, log, wotRows[tool], missing, resolved.logs.size - 1),
        open = { nav, tables -> nav.openTool(tool, tables) },
    )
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
    val check = LocalCarCheck.current
    val hiddenSteps = check.missingSteps + check.failedSteps
    val customer by projectRepo.openCustomer.collectAsState()
    val defaults by projectRepo.defaultProfiles.collectAsState()
    val users by projectRepo.userProfiles.collectAsState()
    val settings = remember(car, defaults, users) { ProfileCatalog.effectiveSettingsFor(car, defaults, users) }
    val changes by logLibrary.changes.collectAsState()
    val listing = remember(car, logId, changes) { logLibrary.listCarCached(car) }
    val log = listing.byRevision.values.firstNotNullOfOrNull { logs -> logs.firstOrNull { it.id == logId } }
    val koin = LocalMxTKoin.current
    val dispatchers = remember(koin) { koin.get<DispatcherProvider>() }
    var raw by remember { mutableStateOf(false) }
    var addRevisionError by remember(car.id, logId) { mutableStateOf<String?>(null) }
    // The revision a BIN was just added as, when the log could not be moved into it.
    var unmovedTo by remember(car.id, logId) { mutableStateOf<Int?>(null) }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val back = log?.revision ?: logId.substringBefore('/').removePrefix("R").toIntOrNull() ?: 0
            TqQuietLink("← Logs", { nav.openCarSection(CarSection.RevisionLogs(back)) }, Modifier.testTag("log-detail-back"))
            if (log == null) {
                val gone = if (listing.unread.isEmpty()) "This log is no longer in ${car.name}'s folders." else "Reading logs…"
                Text(gone, style = typo.bodyMedium, color = colors.text2, modifier = Modifier.testTag("log-detail-missing"))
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
            val flash = if (log.origin == LogOrigin.RECORDED) null else LogVerdicts.lastFlash(car, log.facts)
            // A log whose file is a revision it is not filed under can be moved there: that is also the way back when
            // adding the BIN worked and moving the log did not, after leaving the page too.
            val moveTarget = unmovedTo?.takeIf { n -> n != log.revision && car.revisions.any { it.number == n } }
                ?: (flash as? FlashVerdict.Named)?.revision?.takeIf { it != log.revision }

            fun moveInto(target: Int, inCar: Car) {
                try {
                    val moved = logLibrary.moveToRevision(inCar, log.id, target)
                    unmovedTo = null
                    nav.openCarSection(CarSection.LogDetail(moved.id))
                } catch (e: Exception) {
                    unmovedTo = target
                    addRevisionError = "The log could not be moved into ${revLabel(target)}: " +
                        (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
                }
            }

            if (moveTarget != null) {
                TqOutlineButton(
                    text = "Move log into ${revLabel(moveTarget)}",
                    onClick = {
                        addRevisionError = null
                        moveInto(moveTarget, projectRepo.openCar.value?.takeIf { it.id == car.id } ?: car)
                    },
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("log-detail-move-log"),
                )
            } else if (flash == FlashVerdict.Unknown) {
                val nextRev = (car.revisions.maxOfOrNull { it.number } ?: -1) + 1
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
                                    moveInto(created.number, updatedCar)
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
            }
            // Outside both controls: a failure stays on screen whatever the log's verdict has become.
            addRevisionError?.let { err ->
                Text(
                    text = err,
                    style = typo.bodySmall,
                    color = verdictColor(Tone.BAD),
                    modifier = Modifier.testTag("log-detail-add-revision-error"),
                )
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

            // Parsing the file the way the pages do takes a moment: off the UI thread, once per file.
            val counts by produceState(emptyMap<LogTool, Int>(), car, settings, log.id, log.sha256) {
                value = withContext(dispatchers.io) {
                    LogTool.entries.filter { it.appliesTo(car.family) }
                        .mapNotNull { tool -> wotRows(car, tool, log, settings)?.let { tool to it } }
                        .toMap()
                }
            }
            val mafDraftDiffers = rememberMafDraftFuelDiffers(car.id)
            val fkkvsDraftDiffers = rememberFkkvsDraftFuelDiffers()
            val used = remember(car, log, changes, counts, calibration.tables, mafDraftDiffers, fkkvsDraftDiffers, hiddenSteps) {
                usedByEntries(car, log, logLibrary, calibration.tables, counts, hiddenSteps) {
                    when (it) {
                        LogTool.MAF -> mafDraftDiffers
                        LogTool.FKKVS -> fkkvsDraftDiffers
                        else -> false
                    }
                }
            }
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
