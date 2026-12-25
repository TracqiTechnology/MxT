package ui.screens.logs

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.logs.LogKind
import data.logs.LogScope
import data.logs.LogVerdicts
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.logs.Tone
import data.logs.summary
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCarLogLibrary
import domain.math.map.Map3d
import domain.port.CarLogLibraryRepository
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableRowDivider
import ui.components.tq.tqFocusRing
import ui.navigation.CarSection
import ui.navigation.DUAL_INJECTION_VIEW
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.theme.TqTheme
import java.io.File

/**
 * Provides the active [CalibrationStepId] from [ui.navigation.CalibrationContent] so shared screens
 * (`OptimizerScreen` mounted on both `VE_MODEL` and `SIGNAL_CHAIN`) resolve their exact [LogScope].
 */
val LocalCalibrationStep = compositionLocalOf<CalibrationStepId?> { null }

/** Why a revision with eligible logs is excluded from a multi-revision tool's selection. */
enum class ExclusionReason {
    BOOST_DIFFERS,
    FUEL_DIFFERS,
    LEFT_OUT,
}

data class ExcludedRevision(
    val number: Int,
    val reason: ExclusionReason,
)

/** The logs a tool reads right now: "3 logs from Rev. 326" or "55 logs · 8 revisions". */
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
    /** The tool reads one log: with several in the default scope none is read until one is picked. */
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
    /** Default revision-pooling scope of this tool. */
    val scope: LogScope = LogScope.THIS_REVISION,
    /** Revisions with eligible logs left out of [logs] on multi-revision scopes. */
    val excludedRevisions: List<ExcludedRevision> = emptyList(),
    /** Auto-exclusion reasons (`BOOST_DIFFERS` / `FUEL_DIFFERS`) keyed by revision number for dialog badges. */
    internal val revisionExclusionReasons: Map<Int, ExclusionReason> = emptyMap(),
    /** Missing channels per selected log, aggregated as `(channelName, missingLogCount)`. */
    val missingChannelCounts: List<Pair<String, Int>> = emptyList(),
    /** Missing channels per available log id, for per-log flags in `ChangeLogsDialog`. */
    val missingChannelsByLogId: Map<String, List<String>> = emptyMap(),
    /** The ids this tool would pick automatically when no manual `ToolLogChoice` is active. */
    internal val defaultPickedIds: Set<String> = emptySet(),
    /** Count of eligible logs in the default scope (for single-log "Pick one of ..." wording). */
    private val defaultEligibleCount: Int = 0,
    /** Distinct revisions represented in the default eligible logs. */
    private val defaultEligibleRevisionCount: Int = 0,
    private val onReload: () -> Unit = {},
) {
    fun reload() = onReload()

    val files: List<File> get() = logs.map { it.file }

    /** Every available log of this car grouped by revision, excluding logs from another ECU. */
    val sameEcuAvailable: Map<Int, List<StoredLog>>
        get() = available.mapValues { (_, list) ->
            list.filterNot { LogVerdicts.otherEcu(car, it.facts) }
        }

    /** Changes whenever the set of logs read (or any of their bytes) changes; screens reload on it. */
    val signature: String get() = reloads.toString() + "#" + logs.joinToString("|") { it.id + ":" + it.sha256 }

    /** Inline warning badges shown beside the logs summary ("Rev. 312 left out", "5 without tans"). */
    val leftOutBadges: List<String>
        get() = buildList {
            if (excludedRevisions.size == 1) {
                add("${revLabel(excludedRevisions.single().number)} left out")
            } else if (excludedRevisions.size > 1) {
                add("${excludedRevisions.size} revisions left out")
            }
            for ((channel, count) in missingChannelCounts) {
                add("$count without $channel")
            }
        }

    /** "zeitronix.csv (Zeitronix)", at most three files. */
    private fun unreadNames(): String =
        unread.take(3).joinToString(", ") { "${it.name} (${it.facts.kind.label})" } +
            if (unread.size > 3) " and ${unread.size - 3} more" else ""

    val label: String
        get() {
            val revisions = logs.map { it.revision }.distinct().sorted()
            val n = logs.size
            val noun = if (n == 1) "log" else "logs"
            val waiting = if (defaultEligibleCount > 0) {
                defaultEligibleCount
            } else {
                defaultRevision?.let { available[it].orEmpty().count { log -> !LogVerdicts.otherEcu(car, log.facts) } } ?: 0
            }
            val where = defaultRevision?.let(::revLabel) ?: "this car"
            return when {
                revisions.isEmpty() && single && waiting > 1 ->
                    if (defaultEligibleRevisionCount > 1) "Pick one of $waiting logs"
                    else "Pick one of $where's $waiting logs"
                revisions.isEmpty() && unread.isNotEmpty() ->
                    "No logs in $where that $toolLabel reads. Not read: ${unreadNames()}. " +
                        "$toolLabel reads ${kinds.joinToString(", ") { it.label }}."
                revisions.isEmpty() && otherEcu.isNotEmpty() ->
                    "No logs in $where for this car's ECU. Not read: " +
                        otherEcu.take(3).joinToString(", ") { it.name } + " (${LogVerdicts.OTHER_ECU})"
                revisions.isEmpty() && everyRevision && defaultRevision != null -> "No ${kinds.joinToString(" or ") { it.label }} logs yet"
                revisions.isEmpty() -> defaultRevision?.let { "No logs in ${revLabel(it)} yet" } ?: "No revision to read logs from"
                revisions.size == 1 -> "$n $noun from ${revLabel(revisions.single())}"
                else -> "$n $noun · ${revisions.size} revisions"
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
    OPTIMIZER("optimizer", "Optimizer", LogConsumer.OPTIMIZER),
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

    fun appliesTo(family: EcuPlatform): Boolean =
        EcuModules.forPlatform(family).logs.supportsConsumer(consumer)

    /** The kinds this tool's parser reads for a car of [family]: delegated to the family's [ecu.api.EcuLogAdapter]. */
    fun kinds(family: EcuPlatform): Set<LogKind> =
        EcuModules.forPlatform(family).logs.supportedLogKinds(consumer)

    /** The revision-pooling scope of this tool for [family] and optional [activeStep]. */
    fun scope(family: EcuPlatform, activeStep: CalibrationStepId? = step()): LogScope {
        if (activeStep == CalibrationStepId.VE_MODEL) return LogScope.AGREEING_REVISIONS
        return when (this) {
            OPEN_LOOP_AFR -> LogScope.EVERY_REVISION
            LDRPID, KFVPDKSD, INTAKE_TEMP -> LogScope.AGREEING_REVISIONS
            PLSOL -> if (EcuModules.forPlatform(family).workflow.capabilities.hasDs1FlexMapSwitch) {
                LogScope.SINCE_FUEL_CHANGE
            } else {
                LogScope.AGREEING_REVISIONS
            }
            DUAL_INJECTION, FUEL_TRIM -> LogScope.SINCE_FUEL_CHANGE
            OPTIMIZER, CLOSED_LOOP, OPEN_LOOP, WDKUGDN, FKKVS, KFZW, SIMULATOR -> LogScope.THIS_REVISION
        }
    }

    /** The calibration step where this tool lives, or null when it lives in Simulate. */
    fun step(): CalibrationStepId? = when (this) {
        LDRPID -> CalibrationStepId.BOOST_CONTROL
        OPTIMIZER -> CalibrationStepId.SIGNAL_CHAIN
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
        KFZW -> "KFZW"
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
): ToolLogs = resolveToolLogs(car, tool, logLibrary, activeStep = tool.step())

/** Overload accepting [activeStep] so `CalibrationStepId.VE_MODEL` resolves `AGREEING_REVISIONS` independently of Signal Chain. */
fun resolveToolLogs(
    car: Car,
    tool: LogTool,
    logLibrary: CarLogLibraryRepository,
    activeStep: CalibrationStepId?,
): ToolLogs {
    val isVeModel = tool == LogTool.OPTIMIZER && activeStep == CalibrationStepId.VE_MODEL
    val choiceKey = if (isVeModel) "ve-model" else tool.key
    val toolLabel = if (isVeModel) "VE Model" else tool.label
    val scope = tool.scope(car.family, activeStep)

    val kinds = tool.kinds(car.family)
    val default = logLibrary.defaultRevision(car)?.number
    val choice = logLibrary.getChoice(car.id, choiceKey)?.takeIf { it.defaultRevision == default }
    val all = logLibrary.listCar(car).mapValues { (_, v) -> v.filter { it.facts.kind in kinds } }
    val sameEcuByRev = all.mapValues { (_, list) -> list.filterNot { LogVerdicts.otherEcu(car, it.facts) } }

    val snapshot = logLibrary.analysisSnapshot(car)

    val autoExclusionReasons = LinkedHashMap<Int, ExclusionReason>()
    val defaultRevisions: Set<Int> = when (scope) {
        LogScope.THIS_REVISION -> setOfNotNull(default)
        LogScope.EVERY_REVISION -> sameEcuByRev.keys
        LogScope.AGREEING_REVISIONS -> {
            if (!snapshot.ready) {
                setOfNotNull(default)
            } else {
                val differs = snapshot.boostDiffersRevisions
                for (rev in differs) {
                    if (sameEcuByRev[rev].orEmpty().isNotEmpty()) {
                        autoExclusionReasons[rev] = ExclusionReason.BOOST_DIFFERS
                    }
                }
                sameEcuByRev.keys.filter { it !in differs }.toSet()
            }
        }
        LogScope.SINCE_FUEL_CHANGE -> {
            val agreeing = if (snapshot.ready) snapshot.fuelAgreeingRevisions else null
            if (agreeing == null) {
                setOfNotNull(default)
            } else {
                for (rev in sameEcuByRev.keys) {
                    if (rev !in agreeing && sameEcuByRev[rev].orEmpty().isNotEmpty()) {
                        autoExclusionReasons[rev] = ExclusionReason.FUEL_DIFFERS
                    }
                }
                sameEcuByRev.keys.filter { it in agreeing }.toSet()
            }
        }
    }

    val defaultEligibleLogs = all.toSortedMap()
        .filterKeys { it in defaultRevisions }
        .values
        .flatten()
        .filterNot { LogVerdicts.otherEcu(car, it.facts) }
    val defaultPickedIds = when {
        tool.single -> defaultEligibleLogs.takeIf { it.size == 1 }?.map { it.id }?.toSet().orEmpty()
        else -> defaultEligibleLogs.map { it.id }.toSet()
    }

    val selected = when {
        choice != null -> all.toSortedMap().values.flatten().filter { it.id in choice.ids }
        tool.single -> defaultEligibleLogs.takeIf { it.size == 1 }.orEmpty()
        else -> defaultEligibleLogs
    }
    val selectedIds = selected.mapTo(HashSet()) { it.id }

    val excludedRevisions: List<ExcludedRevision> = if (scope == LogScope.AGREEING_REVISIONS || scope == LogScope.SINCE_FUEL_CHANGE) {
        sameEcuByRev.entries
            .filter { (rev, list) -> rev != RevisionLogStore.UNASSIGNED_REVISION && list.isNotEmpty() && list.none { it.id in selectedIds } }
            .sortedByDescending { it.key }
            .map { (rev, _) -> ExcludedRevision(rev, autoExclusionReasons[rev] ?: ExclusionReason.LEFT_OUT) }
    } else {
        emptyList()
    }

    val missingByLogId = LinkedHashMap<String, List<String>>()
    for ((_, revLogs) in all) {
        for (log in revLogs) {
            val missing = LogChannelCheck.missingChannels(car, tool.consumer, log)
            if (missing.isNotEmpty()) missingByLogId[log.id] = missing
        }
    }

    val missingCountMap = LinkedHashMap<String, Int>()
    for (log in selected) {
        for (ch in missingByLogId[log.id].orEmpty()) {
            missingCountMap[ch] = (missingCountMap[ch] ?: 0) + 1
        }
    }
    val missingChannelCounts = missingCountMap.entries.map { it.key to it.value }

    val otherEcu = default?.let { all[it] }.orEmpty().filter { LogVerdicts.otherEcu(car, it.facts) }
    val screenKinds = LogTool.entries
        .filter { it == tool || (tool.step() != null && it.step() == tool.step()) }
        .filter { it.appliesTo(car.family) }
        .flatMapTo(HashSet()) { it.kinds(car.family) }
    val unread = default?.let { rev -> logLibrary.list(car.id, rev).filter { it.facts.kind !in screenKinds } }.orEmpty()

    return ToolLogs(
        car = car,
        tool = choiceKey,
        kinds = kinds,
        defaultRevision = default,
        logs = selected,
        available = all,
        customised = choice != null,
        single = tool.single,
        everyRevision = tool.everyRevision,
        reloads = logLibrary.reloadCount(car.id, choiceKey),
        toolLabel = toolLabel,
        unread = unread,
        otherEcu = otherEcu,
        scope = scope,
        excludedRevisions = excludedRevisions,
        revisionExclusionReasons = autoExclusionReasons,
        missingChannelCounts = missingChannelCounts,
        missingChannelsByLogId = missingByLogId,
        defaultPickedIds = defaultPickedIds,
        defaultEligibleCount = defaultEligibleLogs.size,
        defaultEligibleRevisionCount = defaultEligibleLogs.map { it.revision }.distinct().size,
        onReload = { logLibrary.bumpReload(car.id, choiceKey) },
    )
}

/** [rememberToolLogs] for [tool] with the kinds it reads for the open car's family. */
@Composable
fun rememberToolLogs(tool: LogTool): ToolLogs? {
    val projectRepo = rememberAppProjectRepository()
    val logLibrary = rememberCarLogLibrary()
    val activeStep = LocalCalibrationStep.current ?: tool.step()
    val car by projectRepo.openCar.collectAsState()
    val current = car ?: return null
    val changes by logLibrary.changes.collectAsState()
    val choiceKey = if (tool == LogTool.OPTIMIZER && activeStep == CalibrationStepId.VE_MODEL) "ve-model" else tool.key
    val choice = logLibrary.getChoice(current.id, choiceKey)
    val default = logLibrary.defaultRevision(current)?.number
    val reloads = logLibrary.reloadCount(current.id, choiceKey)
    return remember(current, changes, choice, default, tool, activeStep, reloads, logLibrary) {
        resolveToolLogs(current, tool, logLibrary, activeStep)
    }
}

/**
 * "3 logs from Rev. 326 · <facts>" or "55 logs · 8 revisions" plus what was left out and why
 * ("Rev. 312 left out", "5 without tans"). Clicking the summary or "Change logs" opens [ChangeLogsDialog];
 * "Import logs into Rev. n…" stays beside it.
 */
@Composable
fun ToolLogsBar(logs: ToolLogs, modifier: Modifier = Modifier, facts: String? = null) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val logLibrary = rememberCarLogLibrary()
    var changing by remember { mutableStateOf(false) }
    val chooser = LocalFileChooser.current
    val nav = LocalNavigationState.current
    var importMessages by remember { mutableStateOf<List<String>>(emptyList()) }
    val revision = logs.defaultRevision
    // Open Loop shows two bars (ME7 log, Zeitronix log): the second has its own tags.
    val tag = if (logs.tool == LogTool.OPEN_LOOP_AFR.key) "tool-logs-afr" else "tool-logs"
    val hasAnyAvailable = logs.logs.isNotEmpty() || logs.available.values.any { it.isNotEmpty() }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val summaryText = logs.label + (facts?.let { " · $it" } ?: "")
            if (hasAnyAvailable) {
                val summaryInteraction = remember { MutableInteractionSource() }
                val summaryHovered by summaryInteraction.collectIsHoveredAsState()
                val summaryFocused by summaryInteraction.collectIsFocusedAsState()
                Box(
                    modifier = Modifier
                        .testTag("$tag-label")
                        .heightIn(min = 24.dp)
                        .tqFocusRing(focused = summaryFocused, color = colors.text, cornerRadius = 4.dp)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .clickable(
                            interactionSource = summaryInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = { changing = true },
                        )
                        .padding(vertical = 2.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = summaryText,
                        style = typo.bodyMedium,
                        color = if (summaryHovered) colors.text else colors.text2,
                    )
                }
            } else {
                Text(
                    text = summaryText,
                    style = typo.bodyMedium,
                    color = colors.text2,
                    modifier = Modifier.testTag("$tag-label"),
                )
            }

            logs.leftOutBadges.forEachIndexed { idx, badge ->
                val warnInteraction = remember { MutableInteractionSource() }
                val warnHovered by warnInteraction.collectIsHoveredAsState()
                val warnFocused by warnInteraction.collectIsFocusedAsState()
                Row(
                    modifier = Modifier
                        .testTag("$tag-warning-$idx")
                        .heightIn(min = 24.dp)
                        .tqFocusRing(focused = warnFocused, color = colors.text, cornerRadius = 4.dp)
                        .then(if (hasAnyAvailable) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                        .then(
                            if (hasAnyAvailable) {
                                Modifier.clickable(
                                    interactionSource = warnInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = { changing = true },
                                )
                            } else Modifier
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusDot(StatusKind.Warn, size = 7.dp)
                    Text(
                        text = badge,
                        style = typo.bodySmall,
                        color = if (warnHovered && hasAnyAvailable) colors.text else colors.text2,
                    )
                }
            }

            if (hasAnyAvailable) {
                TqLink("Change logs", onClick = { changing = true }, modifier = Modifier.testTag("$tag-change"))
            }
            if (revision != null) {
                val import = {
                    val picked = chooser.openMultiple("Import logs into ${revLabel(revision)}")
                    if (picked.isNotEmpty()) {
                        val results = importInto(logs, revision, picked, logLibrary)
                        importMessages = results.map { it.summary(revision) }
                    }
                }
                if (!hasAnyAvailable) {
                    TqPrimaryButton(
                        text = "Import logs into ${revLabel(revision)}…",
                        onClick = import,
                        small = true,
                        modifier = Modifier.testTag("$tag-import"),
                    )
                } else {
                    TqLink(
                        text = "Import logs into ${revLabel(revision)}…",
                        onClick = import,
                        modifier = Modifier.testTag("$tag-import"),
                    )
                }
            }
            if (logs.logs.isNotEmpty()) {
                TqQuietLink("Reload", onClick = { logs.reload() }, modifier = Modifier.testTag("$tag-reload"))
            }
            if (logs.logs.isEmpty() && nav != null) {
                TqLink("Open Logger", onClick = { nav.openCarSection(CarSection.Logger) }, modifier = Modifier.testTag("$tag-open-logger"))
            }
        }
        importMessages.forEach {
            Text(it, style = typo.bodySmall, color = colors.text2, modifier = Modifier.testTag("$tag-import-result"))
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
        val added = results.filterIsInstance<ImportResult.Imported>()
            .filterNot { LogVerdicts.otherEcu(logs.car, it.log.facts) }
            .map { it.log.id }
        logLibrary.setChoice(logs.car.id, logs.tool, choice.copy(ids = choice.ids + added))
    }
    return results
}

@Composable
internal fun ChangeLogsDialog(logs: ToolLogs, onDismiss: () -> Unit) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val nav = LocalNavigationState.current
    val chooser = LocalFileChooser.current
    val logLibrary = rememberCarLogLibrary()
    var picked by remember { mutableStateOf(logs.logs.map { it.id }.toSet()) }
    var messages by remember { mutableStateOf<List<String>>(emptyList()) }
    val changes by logLibrary.changes.collectAsState()
    val car = logs.car

    // Re-read after an import made inside the dialog.
    val listing = remember(changes, car, logs.kinds) {
        logLibrary.listCar(car).mapValues { (_, v) -> v.filter { it.facts.kind in logs.kinds } }
    }

    val allRevsDesc = remember(car.revisions) { car.revisions.sortedByDescending { it.number } }
    val visibleRevisions = remember(allRevsDesc, listing, logs.defaultRevision) {
        val withLogs = allRevsDesc.filter { listing[it.number].orEmpty().isNotEmpty() }
        if (withLogs.isNotEmpty()) withLogs
        else listOfNotNull(allRevsDesc.firstOrNull { it.number == logs.defaultRevision } ?: allRevsDesc.firstOrNull())
    }

    // Initial expansion: expand single-revision dialogs, partially ticked revisions, or unpicked single-log tools.
    var expandedRevs by remember {
        mutableStateOf(
            buildSet {
                if (visibleRevisions.size == 1) {
                    add(visibleRevisions.single().number)
                } else {
                    for (rev in visibleRevisions) {
                        val revLogs = listing[rev.number].orEmpty()
                        val tickedInRev = revLogs.count { it.id in picked }
                        if ((tickedInRev in 1 until revLogs.size) || (logs.single && picked.isEmpty())) {
                            add(rev.number)
                        }
                    }
                }
            }
        )
    }

    val visibleLogs = visibleRevisions.flatMap { listing[it.number].orEmpty() }
    val totalCount = visibleLogs.size
    val pickedCount = visibleLogs.count { it.id in picked }
    val selectableAllIds = remember(visibleLogs, car) {
        val sameEcu = visibleLogs.filterNot { LogVerdicts.otherEcu(car, it.facts) }.map { it.id }.toSet()
        sameEcu.ifEmpty { visibleLogs.map { it.id }.toSet() }
    }
    val allState = when {
        totalCount == 0 || pickedCount == 0 -> ToggleableState.Off
        selectableAllIds.isNotEmpty() && selectableAllIds.all { it in picked } && pickedCount >= selectableAllIds.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Plate(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(min = 320.dp, max = 560.dp)
                .fillMaxWidth()
                .testTag("change-logs-dialog"),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 22.dp),
        ) {
            Text(
                text = "Change logs",
                style = typo.titleLarge,
                color = colors.text,
                modifier = Modifier.padding(bottom = 12.dp),
            )

            if (!logs.single && visibleRevisions.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .testTag("change-logs-all"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TqTriStateCheckbox(
                        state = allState,
                        onClick = {
                            picked = if (allState == ToggleableState.On) emptySet() else selectableAllIds
                        },
                        contentDescription = "All revisions",
                        modifier = Modifier.testTag("change-logs-all-check"),
                    )
                    Text(
                        text = "All revisions",
                        style = typo.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.text,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "$pickedCount of $totalCount ${if (totalCount == 1) "log" else "logs"}",
                        style = typo.labelMedium,
                        color = colors.text2,
                        modifier = Modifier.testTag("change-logs-count"),
                    )
                    Spacer(Modifier.width(28.dp))
                }
                TqTableRowDivider()
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                visibleRevisions.forEach { rev ->
                    val revLogs = listing[rev.number].orEmpty()
                    val tickedCount = revLogs.count { it.id in picked }
                    val revState = when {
                        revLogs.isEmpty() || tickedCount == 0 -> ToggleableState.Off
                        tickedCount == revLogs.size -> ToggleableState.On
                        else -> ToggleableState.Indeterminate
                    }
                    val isExpanded = rev.number in expandedRevs
                    val exclReason = logs.revisionExclusionReasons[rev.number]

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .testTag("change-logs-rev-${rev.number}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TqTriStateCheckbox(
                            state = revState,
                            onClick = {
                                if (logs.single) {
                                    if (revLogs.size == 1) {
                                        val id = revLogs.single().id
                                        picked = if (id in picked) emptySet() else setOf(id)
                                    } else {
                                        expandedRevs = if (isExpanded) expandedRevs - rev.number else expandedRevs + rev.number
                                    }
                                } else {
                                    val allIds = revLogs.map { it.id }.toSet()
                                    if (revState == ToggleableState.On) {
                                        picked = picked - allIds
                                    } else {
                                        val sameEcu = revLogs.filterNot { LogVerdicts.otherEcu(car, it.facts) }.map { it.id }.toSet()
                                        picked = picked + (sameEcu.ifEmpty { allIds })
                                    }
                                }
                            },
                            contentDescription = "${revLabel(rev.number)}, ${revLogs.size} ${if (revLogs.size == 1) "log" else "logs"}",
                            modifier = Modifier.testTag("change-logs-rev-check-${rev.number}"),
                        )

                        FlowRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = revLabel(rev.number),
                                style = typo.monoNumbers.copy(fontWeight = FontWeight.Bold),
                                color = colors.text,
                            )
                            if (rev.name.isNotBlank()) {
                                Text(
                                    text = rev.name,
                                    style = typo.bodyMedium,
                                    color = colors.text2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (rev.onTheCar) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    StatusDot(StatusKind.Ok, size = 7.dp)
                                    Text("On the car", style = typo.bodySmall, color = colors.text2)
                                }
                            }
                            if (exclReason == ExclusionReason.BOOST_DIFFERS) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    StatusDot(StatusKind.Warn, size = 7.dp)
                                    Text("Boost differs", style = typo.bodySmall, color = colors.text2)
                                }
                            } else if (exclReason == ExclusionReason.FUEL_DIFFERS) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    StatusDot(StatusKind.Warn, size = 7.dp)
                                    Text("Fuel differs", style = typo.bodySmall, color = colors.text2)
                                }
                            }
                        }

                        Text(
                            text = "${revLogs.size} ${if (revLogs.size == 1) "log" else "logs"}",
                            style = typo.labelMedium,
                            color = colors.text2,
                        )

                        ExpandChevronButton(
                            expanded = isExpanded,
                            contentDescription = if (isExpanded) "Hide ${revLabel(rev.number)}'s logs" else "Show ${revLabel(rev.number)}'s logs",
                            onClick = {
                                expandedRevs = if (isExpanded) expandedRevs - rev.number else expandedRevs + rev.number
                            },
                            modifier = Modifier.testTag("change-logs-expand-${rev.number}"),
                        )
                    }

                    if (isExpanded) {
                        revLogs.forEach { log ->
                            val logChecked = log.id in picked
                            val missing = logs.missingChannelsByLogId[log.id].orEmpty()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 26.dp)
                                    .heightIn(min = 48.dp)
                                    .testTag("change-logs-row-${log.id}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TqTriStateCheckbox(
                                    state = if (logChecked) ToggleableState.On else ToggleableState.Off,
                                    onClick = {
                                        picked = when {
                                            logChecked -> picked - log.id
                                            logs.single -> setOf(log.id)
                                            else -> picked + log.id
                                        }
                                    },
                                    contentDescription = log.name,
                                    modifier = Modifier.testTag("change-logs-check-${log.id}"),
                                )
                                Column(
                                    modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = log.name,
                                        style = typo.labelMedium,
                                        color = colors.text,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                        itemVerticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(logLine(log), style = typo.bodySmall, color = colors.text2)
                                        missing.forEach { ch ->
                                            Row(
                                                modifier = Modifier
                                                    .semantics(mergeDescendants = true) {}
                                                    .testTag("change-logs-missing-${log.id}"),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                StatusDot(StatusKind.Warn, size = 7.dp)
                                                Text("No $ch", style = typo.bodySmall, color = colors.text2)
                                            }
                                        }
                                    }
                                    if (LogVerdicts.otherEcu(car, log.facts)) {
                                        Text(
                                            text = LogVerdicts.OTHER_ECU,
                                            style = typo.bodySmall,
                                            color = verdictColor(Tone.BAD),
                                            modifier = Modifier.testTag("change-logs-other-ecu-${log.id}").marked(Tone.BAD),
                                        )
                                    }
                                }
                                if (nav != null) {
                                    TqQuietLink(
                                        text = "Details",
                                        onClick = {
                                            onDismiss()
                                            nav.openCarSection(CarSection.LogDetail(log.id))
                                        },
                                        underline = true,
                                        modifier = Modifier.testTag("change-logs-detail-${log.id}"),
                                    )
                                }
                            }
                        }

                        TqLink(
                            text = "Import logs into ${revLabel(rev.number)}…",
                            onClick = {
                                val files = chooser.openMultiple("Import logs into ${revLabel(rev.number)}")
                                if (files.isNotEmpty()) {
                                    val results = logLibrary.import(car, rev.number, files)
                                    messages = results.map { it.summary(rev.number) }
                                    if (!logs.single) {
                                        picked = picked + results.filterIsInstance<ImportResult.Imported>()
                                            .filterNot { LogVerdicts.otherEcu(car, it.log.facts) }
                                            .map { it.log.id }
                                    }
                                }
                            },
                            modifier = Modifier
                                .padding(start = 62.dp, top = 2.dp, bottom = 8.dp)
                                .testTag("change-logs-import-${rev.number}"),
                        )
                    }
                }

                messages.forEach {
                    Text(
                        text = it,
                        style = typo.bodySmall,
                        color = colors.text2,
                        modifier = Modifier.padding(top = 4.dp).testTag("change-logs-import-result"),
                    )
                }
                if (picked.isEmpty()) {
                    Text(
                        text = "Tick at least one log to read.",
                        style = typo.bodySmall,
                        color = colors.text3,
                        modifier = Modifier.padding(top = 6.dp).testTag("change-logs-none"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TqOutlineButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    size = TqButtonSize.LARGE,
                    modifier = Modifier.testTag("change-logs-cancel"),
                )
                TqPrimaryButton(
                    text = "Apply",
                    onClick = {
                        val default = logs.defaultRevision
                        if (default != null) {
                            if (picked == logs.defaultPickedIds) {
                                logLibrary.resetChoice(car.id, logs.tool)
                            } else {
                                logLibrary.setChoice(
                                    car.id,
                                    logs.tool,
                                    CarLogLibraryRepository.ToolLogChoice(default, picked),
                                )
                            }
                        }
                        onDismiss()
                    },
                    size = TqButtonSize.LARGE,
                    enabled = picked.isNotEmpty(),
                    modifier = Modifier.testTag("change-logs-apply"),
                )
            }
        }
    }
}

/**
 * Token-styled three-state checkbox for [ChangeLogsDialog] using `TqTheme` tokens,
 * `Role.Checkbox` + `ToggleableState` semantics, unclipped `tqFocusRing`, and a 44 dp touch target.
 */
@Composable
private fun TqTriStateCheckbox(
    state: ToggleableState,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val active = state != ToggleableState.Off
    val boxShape = RoundedCornerShape(4.dp)

    val fillColor = if (active) colors.violet else Color.Transparent
    val borderColor = when {
        active -> colors.violet
        isHovered -> colors.controlEdgeHover
        else -> colors.outlineBorder
    }

    Box(
        modifier = modifier
            .size(36.dp)
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics { this.contentDescription = contentDescription }
            .triStateToggleable(
                state = state,
                onClick = onClick,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Checkbox,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 4.dp)
                .clip(boxShape)
                .background(fillColor, boxShape)
                .border(1.5.dp, borderColor, boxShape),
            contentAlignment = Alignment.Center,
        ) {
            if (active) {
                val markColor = colors.onAccent
                Canvas(Modifier.size(12.dp)) {
                    val stroke = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    if (state == ToggleableState.Indeterminate) {
                        drawLine(
                            color = markColor,
                            start = Offset(size.width * 0.20f, size.height * 0.50f),
                            end = Offset(size.width * 0.80f, size.height * 0.50f),
                            strokeWidth = stroke.width,
                            cap = StrokeCap.Round,
                        )
                    } else {
                        val path = Path().apply {
                            moveTo(size.width * 0.16f, size.height * 0.52f)
                            lineTo(size.width * 0.40f, size.height * 0.76f)
                            lineTo(size.width * 0.84f, size.height * 0.24f)
                        }
                        drawPath(path = path, color = markColor, style = stroke)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandChevronButton(
    expanded: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val strokeColor = if (isHovered) colors.text else colors.text3

    Box(
        modifier = modifier
            .size(32.dp)
            .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (isHovered) colors.controlHover else Color.Transparent)
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics {
                this.contentDescription = contentDescription
                this.stateDescription = if (expanded) "expanded" else "collapsed"
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(14.dp)) {
            val path = Path().apply {
                if (expanded) {
                    moveTo(size.width * 0.20f, size.height * 0.65f)
                    lineTo(size.width * 0.50f, size.height * 0.35f)
                    lineTo(size.width * 0.80f, size.height * 0.65f)
                } else {
                    moveTo(size.width * 0.20f, size.height * 0.35f)
                    lineTo(size.width * 0.50f, size.height * 0.65f)
                    lineTo(size.width * 0.80f, size.height * 0.35f)
                }
            }
            drawPath(
                path = path,
                color = strokeColor,
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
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
