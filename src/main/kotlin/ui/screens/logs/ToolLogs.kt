package ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.logs.ImportResult
import data.logs.LogKind
import data.logs.LogPolicy
import data.logs.LogVerdicts
import data.logs.Tone
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import data.logs.StoredLog
import data.logs.summary
import data.project.Car
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCarLogLibrary
import domain.math.map.Map3d
import domain.port.CarLogLibraryRepository
import ui.components.LocalFileChooser
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.navigation.CarSection
import ui.navigation.DUAL_INJECTION_VIEW
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.projects.LinkText
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import java.io.File

/** The logs a tool reads right now: "3 logs from Rev. 0". */
class ToolLogs internal constructor(
    val car: Car,
    val tool: String,
    internal val kinds: Set<LogKind>,
    /** The revision the tool reads from unless the user changed the choice; null for a car without revisions. */
    val defaultRevision: Int?,
    /** The logs read now, in revision then time order. */
    val logs: List<StoredLog>,
    /** Every log of the car of a kind this tool reads, by revision. */
    internal val available: Map<Int, List<StoredLog>>,
    val customised: Boolean,
    /** The tool reads one log: with several in the default revision none is read until one is picked. */
    val single: Boolean = false,
    /** The tool reads the logs of every revision unless the user picked some. */
    val everyRevision: Boolean = false,
    /** How often the user asked to read the same logs again (a screen that dropped its results after a write). */
    val reloads: Int = 0,
    /** How the screen names the tool, in the line that says why a log it holds is not read. */
    val toolLabel: String = "",
    /** The logs of the default revision that no tool of this screen reads: they are the car's, this screen cannot use them. */
    internal val unread: List<StoredLog> = emptyList(),
    /** The logs of the default revision this tool reads by kind but that name another ECU than the car's: not read unless ticked. */
    internal val otherEcu: List<StoredLog> = emptyList(),
    private val onReload: () -> Unit = {},
) {
    fun reload() = onReload()

    val files: List<File> get() = logs.map { it.file }

    /** Every available log of this car grouped by revision, excluding logs from another ECU. */
    val sameEcuAvailable: Map<Int, List<StoredLog>>
        get() = available.mapValues { (_, list) ->
            list.filterNot { LogVerdicts.otherEcu(car, it.facts) }
        }

    /** Which logs, by content: the same for every screen that reads this selection. */
    val selection: String get() = logs.joinToString("|") { it.id + ":" + it.sha256 }

    /** Changes whenever the set of logs read (or any of their bytes) changes; screens reload on it. */
    val signature: String get() = reloads.toString() + "#" + logs.joinToString("|") { it.id + ":" + it.sha256 }

    /** "zeitronix.csv (Zeitronix)", at most three files. */
    private fun unreadNames(): String =
        unread.take(3).joinToString(", ") { "${it.name} (${it.facts.kind.label})" } +
            if (unread.size > 3) " and ${unread.size - 3} more" else ""

    val label: String
        get() {
            val revisions = logs.map { it.revision }.distinct().sorted()
            val n = logs.size
            val noun = if (n == 1) "log" else "logs"
            val waiting = defaultRevision?.let { available[it].orEmpty().count { log -> !LogVerdicts.otherEcu(car, log.facts) } } ?: 0
            val where = defaultRevision?.let(::revLabel) ?: "this car"
            return when {
                revisions.isEmpty() && single && waiting > 1 -> "Pick one of $where's $waiting logs"
                revisions.isEmpty() && unread.isNotEmpty() ->
                    "No logs in $where that $toolLabel reads. Not read: ${unreadNames()}. " +
                        "$toolLabel reads ${kinds.joinToString(", ") { it.label }}."
                revisions.isEmpty() && otherEcu.isNotEmpty() ->
                    "No logs in $where for this car's ECU. Not read: " +
                        otherEcu.take(3).joinToString(", ") { it.name } + " (${LogVerdicts.OTHER_ECU})"
                revisions.isEmpty() && everyRevision && defaultRevision != null -> "No ${kinds.joinToString(" or ") { it.label }} logs yet"
                revisions.isEmpty() -> defaultRevision?.let { "No logs in ${revLabel(it)} yet" } ?: "No revision to read logs from"
                else -> "$n $noun from ${revisions.joinToString(", ") { revLabel(it) }}"
            }
        }
}

/** The tools that read a car's logs, for the keys of [LogChoices] and the "Used by" list of a log. */
enum class LogTool(
    val key: String,
    val label: String,
    val consumer: LogConsumer,
    /** The tool reads one log, not all of a revision's (Dual Injection's PFI log). */
    val single: Boolean = false,
    /** The tool reads its logs from every revision: a wideband log says nothing about the BIN it was recorded on. */
    val everyRevision: Boolean = false,
) {
    LDRPID("ldrpid", "LDRPID", LogConsumer.LDRPID),
    OPTIMIZER("optimizer", "Signal Chain", LogConsumer.OPTIMIZER),
    VE_MODEL("ve-model", "VE Model", LogConsumer.OPTIMIZER),
    FUEL_TRIM("fuel-trim", "Fuel trim", LogConsumer.FUEL_TRIM),
    PLSOL("plsol", "PLSOL", LogConsumer.PLSOL),
    CLOSED_LOOP("closed-loop", "Closed loop", LogConsumer.CLOSED_LOOP),
    OPEN_LOOP("open-loop", "Open loop", LogConsumer.OPEN_LOOP),
    OPEN_LOOP_AFR("open-loop-afr", "Open loop (Zeitronix)", LogConsumer.OPEN_LOOP_AFR, everyRevision = true),
    KFVPDKSD("kfvpdksd", "KFVPDKSD/E", LogConsumer.KFVPDKSD),
    WDKUGDN("wdkugdn", "WDKUGDN", LogConsumer.WDKUGDN),
    DUAL_INJECTION("dual-injection", "Dual injection", LogConsumer.DUAL_INJECTION, single = true),
    FKKVS("fkkvs", "FKKVS Linearization", LogConsumer.FKKVS),
    KFZW("kfzw", "KFZW Knock Overlay", LogConsumer.KFZW_KNOCK),
    INTAKE_TEMP("intake-temp", "Intake temperature", LogConsumer.INTAKE_TEMP),
    SIMULATOR("simulator", "Simulate", LogConsumer.SIMULATOR);

    fun appliesTo(family: EcuPlatform): Boolean {
        val module = EcuModules.forPlatform(family)
        // VE Model reads the Optimizer's kind of log, and only a family with the step has the tool.
        return module.logs.supportsConsumer(consumer) &&
            (this != VE_MODEL || module.workflow.calibrationGroups.any { CalibrationStepId.VE_MODEL in it.steps })
    }

    /** The kinds this tool's parser reads for a car of [family]: delegated to the family's [ecu.api.EcuLogAdapter]. */
    fun kinds(family: EcuPlatform): Set<LogKind> =
        EcuModules.forPlatform(family).logs.supportedLogKinds(consumer)

    /** The calibration step where this tool lives, or null when it lives in Simulate. */
    fun step(): CalibrationStepId? = when (this) {
        LDRPID -> CalibrationStepId.BOOST_CONTROL
        OPTIMIZER -> CalibrationStepId.SIGNAL_CHAIN
        VE_MODEL -> CalibrationStepId.VE_MODEL
        FUEL_TRIM -> CalibrationStepId.FUEL_TRIM
        PLSOL -> CalibrationStepId.BOOST_REQUEST
        CLOSED_LOOP -> CalibrationStepId.CLOSED_LOOP
        OPEN_LOOP, OPEN_LOOP_AFR -> CalibrationStepId.OPEN_LOOP
        KFVPDKSD -> CalibrationStepId.THROTTLE_HANDOFF
        WDKUGDN -> CalibrationStepId.ALPHA_N
        DUAL_INJECTION -> CalibrationStepId.PFI_SHARE
        FKKVS -> CalibrationStepId.INJECTORS
        KFZW -> CalibrationStepId.TORQUE_TIMING
        INTAKE_TEMP -> CalibrationStepId.INTAKE_TEMP
        SIMULATOR -> null
    }

    /** The view inside [step] that this tool opens on, when the step holds more than one. */
    fun stepView(): String? = when (this) {
        KFZW -> "Knock"
        else -> null
    }
}

/**
 * Opens the page [tool] is on. Where the open car's [tables] have no port injection, PFI Share is not offered and
 * Dual injection is a page of Injectors.
 */
fun NavigationState.openTool(tool: LogTool, tables: List<Pair<TableDefinition, Map3d>>) {
    val step = tool.step()
    when {
        step == null -> openCarSection(CarSection.Simulate)
        step == CalibrationStepId.PFI_SHARE && !EcuModules.forPlatform(ecuPlatform).workflow.offersStep(step, tables) ->
            openStep(CalibrationStepId.INJECTORS, DUAL_INJECTION_VIEW)
        else -> openStep(step, tool.stepView())
    }
}

/** What [tool] of [car] reads now, outside composition (the same rule [rememberToolLogs] uses). */
fun resolveToolLogs(
    car: Car,
    tool: LogTool,
    logLibrary: CarLogLibraryRepository,
): ToolLogs {
    val kinds = tool.kinds(car.family)
    val default = logLibrary.defaultRevision(car)?.number
    val choice = logLibrary.getChoice(car.id, tool.key)?.takeIf { it.defaultRevision == default }
    val all = logLibrary.listCar(car).mapValues { (_, v) -> v.filter { it.facts.kind in kinds } }
    // A log that names another ECU than the car's is the car's, but no tool reads it until the user ticks it.
    val ofThisEcu = default?.let { all[it] }.orEmpty().filterNot { LogVerdicts.otherEcu(car, it.facts) }
    val selected = when {
        choice != null -> all.values.flatten().filter { it.id in choice.ids }
        tool.single -> ofThisEcu.takeIf { it.size == 1 }.orEmpty()
        tool.everyRevision -> all.toSortedMap().values.flatten().filterNot { LogVerdicts.otherEcu(car, it.facts) }
        else -> ofThisEcu
    }
    val otherEcu = default?.let { all[it] }.orEmpty().filter { LogVerdicts.otherEcu(car, it.facts) }
    // A log of a kind none of this screen's tools reads (a Zeitronix export on KFVPDKSD) is still the car's: say so.
    val screenKinds = LogTool.entries
        .filter { it == tool || (tool.step() != null && it.step() == tool.step()) }
        .filter { it.appliesTo(car.family) }
        .flatMapTo(HashSet()) { it.kinds(car.family) }
    val unread = default?.let { rev -> logLibrary.list(car.id, rev).filter { it.facts.kind !in screenKinds } }.orEmpty()
    return ToolLogs(
        car = car,
        tool = tool.key,
        kinds = kinds,
        defaultRevision = default,
        logs = selected,
        available = all,
        customised = choice != null,
        single = tool.single,
        everyRevision = tool.everyRevision,
        reloads = logLibrary.reloadCount(car.id, tool.key),
        toolLabel = tool.label,
        unread = unread,
        otherEcu = otherEcu,
        onReload = { logLibrary.bumpReload(car.id, tool.key) },
    )
}

/** [rememberToolLogs] for [tool] with the kinds it reads for the open car's family. */
@Composable
fun rememberToolLogs(tool: LogTool): ToolLogs? {
    val projectRepo = rememberAppProjectRepository()
    val logLibrary = rememberCarLogLibrary()
    val car by projectRepo.openCar.collectAsState()
    val current = car ?: return null
    val changes by logLibrary.changes.collectAsState()
    val choice = logLibrary.getChoice(current.id, tool.key)
    val default = logLibrary.defaultRevision(current)?.number
    val reloads = logLibrary.reloadCount(current.id, tool.key)
    return remember(current, changes, choice, default, tool, reloads, logLibrary) {
        resolveToolLogs(current, tool, logLibrary)
    }
}

/**
 * "3 logs from Rev. 0 · <facts>" and the "Change logs" link. With no log in the default revision it says so and
 * offers the import. [facts] is only what the tool itself computed from the logs it loaded.
 */
@Composable
fun ToolLogsBar(logs: ToolLogs, modifier: Modifier = Modifier, facts: String? = null) {
    val c = projectColors()
    val logLibrary = rememberCarLogLibrary()
    var changing by remember { mutableStateOf(false) }
    val chooser = LocalFileChooser.current
    val nav = LocalNavigationState.current
    var importMessages by remember { mutableStateOf<List<String>>(emptyList()) }
    val revision = logs.defaultRevision
    // Open Loop shows two bars (ME7 log, Zeitronix log): the second has its own tags.
    val tag = if (logs.tool == LogTool.OPEN_LOOP_AFR.key) "tool-logs-afr" else "tool-logs"

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                logs.label + (facts?.let { " · $it" } ?: ""),
                style = ProjectType.body(), color = c.text,
                modifier = Modifier.testTag("$tag-label"),
            )
            if (logs.logs.isNotEmpty() || logs.available.values.any { it.isNotEmpty() }) {
                LinkText("Change logs", { changing = true }, Modifier.testTag("$tag-change"))
            }
            if (revision != null) {
                val import = {
                    val picked = chooser.openMultiple("Import logs into ${revLabel(revision)}")
                    if (picked.isNotEmpty()) {
                        val results = importInto(logs, revision, picked, logLibrary)
                        importMessages = results.map { it.summary(revision) }
                    }
                }
                // With nothing to read yet, importing is the one thing to do here: the bar's filled action.
                if (logs.logs.isEmpty() && logs.available.values.all { it.isEmpty() }) {
                    TqPrimaryButton("Import logs into ${revLabel(revision)}…", onClick = import, small = true, modifier = Modifier.testTag("$tag-import"))
                } else {
                    LinkText("Import logs into ${revLabel(revision)}…", import, Modifier.testTag("$tag-import"))
                }
            }
            if (logs.logs.isNotEmpty()) {
                LinkText("Reload", { logs.reload() }, Modifier.testTag("$tag-reload"))
            }
            if (logs.logs.isEmpty() && nav != null) {
                LinkText("Open Logger", { nav.openCarSection(CarSection.Logger) }, Modifier.testTag("$tag-open-logger"))
            }
        }
        importMessages.forEach {
            Text(it, style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("$tag-import-result"))
        }
    }

    if (changing) {
        ChangeLogsDialog(logs, onDismiss = { changing = false })
    }
}

/**
 * Imports [files] into R[revision] and, when the user had picked logs by hand on a tool that reads several, adds the
 * new ones to the pick, except other-ECU logs (the default set leaves those out too). A single-log tool's pick is left
 * as it is: a second id would leave the tool reading none.
 */
internal fun importInto(
    logs: ToolLogs,
    revision: Int,
    files: List<File>,
    logLibrary: CarLogLibraryRepository,
): List<ImportResult> {
    val results = logLibrary.import(logs.car, revision, files)
    val choice = logLibrary.getChoice(logs.car.id, logs.tool)
    if (choice != null && !logs.single) {
        val added = results.filterIsInstance<ImportResult.Imported>().filterNot { LogVerdicts.otherEcu(logs.car, it.log.facts) }.map { it.log.id }
        logLibrary.setChoice(logs.car.id, logs.tool, choice.copy(ids = choice.ids + added))
    }
    return results
}

@Composable
internal fun ChangeLogsDialog(logs: ToolLogs, onDismiss: () -> Unit) {
    val c = projectColors()
    val nav = LocalNavigationState.current
    val chooser = LocalFileChooser.current
    val logLibrary = rememberCarLogLibrary()
    var picked by remember { mutableStateOf(logs.logs.map { it.id }.toSet()) }
    var messages by remember { mutableStateOf<List<String>>(emptyList()) }
    val changes by logLibrary.changes.collectAsState()
    val car = logs.car
    // Re-read after an import made inside the dialog.
    val listing = remember(changes) {
        logLibrary.listCar(car).mapValues { (_, v) -> v.filter { it.facts.kind in logs.kinds } }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change logs") },
        text = {
            Column(
                Modifier.widthIn(min = 460.dp, max = 640.dp).heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                car.revisions.sortedByDescending { it.number }.forEach { rev ->
                    val revLogs = listing[rev.number].orEmpty()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "${revLabel(rev.number)} · ${rev.name}", style = ProjectType.title(), color = c.text,
                            modifier = Modifier.weight(1f),
                        )
                        LinkText("Import logs into ${revLabel(rev.number)}…", {
                            val files = chooser.openMultiple("Import logs into ${revLabel(rev.number)}")
                            if (files.isNotEmpty()) {
                                val results = logLibrary.import(car, rev.number, files)
                                messages = results.map { it.summary(rev.number) }
                                if (!logs.single) {
                                    picked = picked + results.filterIsInstance<ImportResult.Imported>()
                                        .filterNot { LogVerdicts.otherEcu(car, it.log.facts) }.map { it.log.id }
                                }
                            }
                        }, Modifier.testTag("change-logs-import-${rev.number}"))
                    }
                    if (revLogs.isEmpty()) {
                        Text("No logs", style = ProjectType.small(), color = c.text3)
                    }
                    revLogs.forEach { log ->
                        Row(
                            Modifier.fillMaxWidth().testTag("change-logs-row-${log.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = log.id in picked,
                                onCheckedChange = { on ->
                                    picked = when {
                                        !on -> picked - log.id
                                        logs.single -> setOf(log.id)
                                        else -> picked + log.id
                                    }
                                },
                                modifier = Modifier.testTag("change-logs-check-${log.id}"),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(log.name, style = ProjectType.mono(), color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(logLine(log), style = ProjectType.small(), color = c.text2)
                                if (LogVerdicts.otherEcu(car, log.facts)) {
                                    Text(
                                        LogVerdicts.OTHER_ECU, style = ProjectType.small(), color = verdictColor(Tone.BAD),
                                        modifier = Modifier.testTag("change-logs-other-ecu-${log.id}").marked(Tone.BAD),
                                    )
                                }
                            }
                            if (nav != null) {
                                LinkText("Details", {
                                    onDismiss()
                                    nav.openCarSection(CarSection.LogDetail(log.id))
                                }, Modifier.testTag("change-logs-detail-${log.id}"))
                            }
                        }
                    }
                }
                messages.forEach {
                    Text(it, style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("change-logs-import-result"))
                }
                if (picked.isEmpty()) {
                    Text("Tick at least one log to read.", style = ProjectType.small(), color = c.text3, modifier = Modifier.testTag("change-logs-none"))
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (logs.customised) {
                    TqOutlineButton(if (logs.everyRevision) "Use every log" else "Use ${logs.defaultRevision?.let(::revLabel) ?: "this car"}'s logs", {
                        logLibrary.resetChoice(car.id, logs.tool)
                        onDismiss()
                    }, modifier = Modifier.testTag("change-logs-reset"))
                }
                // A tool with no log keeps the results of the logs it read: at least one log has to be ticked.
                TqPrimaryButton("Apply", {
                    val default = logs.defaultRevision
                    if (default != null) logLibrary.setChoice(car.id, logs.tool, CarLogLibraryRepository.ToolLogChoice(default, picked))
                    onDismiss()
                }, modifier = Modifier.testTag("change-logs-apply"), enabled = picked.isNotEmpty())
            }
        },
        dismissButton = { TqOutlineButton("Cancel", onDismiss, modifier = Modifier.testTag("change-logs-cancel")) },
    )
}

/** "ME7Logger · 2018-07-22 13:10 · 6:00" - what the file states, parts it lacks left out. */
internal fun logLine(log: StoredLog): String = listOfNotNull(
    log.facts.kind.source,
    log.facts.startedAt?.let { runCatching { java.time.LocalDateTime.parse(it) }.getOrNull() }
        ?.let { "%tF %<tR".format(java.util.Locale.ROOT, it) },
    log.facts.durationSeconds?.let(::formatDuration),
).joinToString(" · ")

internal fun formatDuration(seconds: Double): String {
    val total = seconds.toLong()
    return if (total >= 3600) "%d:%02d:%02d".format(java.util.Locale.ROOT, total / 3600, total % 3600 / 60, total % 60)
    else "%d:%02d".format(java.util.Locale.ROOT, total / 60, total % 60)
}
