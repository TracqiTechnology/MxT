package ui.screens.logs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import data.logs.CorrectionMapGroup
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.profile.ProfileCatalog
import data.repository.StoreCarLogLibraryRepository
import data.logs.LogRange
import data.logs.LogPlatformWarning
import data.logs.automaticLogExclusions
import data.logs.platformWarnings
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
import data.project.Revision
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberBinWriteGateway
import di.rememberCarLogLibrary
import di.rememberDraftRepository
import data.project.draft.DraftCar
import domain.math.map.Map3d
import domain.model.platform.CalibrationPlatform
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
import ui.navigation.label
import ui.theme.TqTheme
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Why a revision with eligible logs is excluded from a multi-revision tool's selection. */
enum class ExclusionReason {
    BOOST_DIFFERS,
    FUEL_DIFFERS,
    CORRECTION_FUEL_DIFFERS,
    IGNITION_DIFFERS,
    VE_DIFFERS,
    /** Logged at the other pressure scale: a 5120 sensor's halved signals against full ones. */
    SCALE_DIFFERS,
    LEFT_OUT,
}

private fun ExclusionReason.correctionLabel(): String? = when (this) {
    ExclusionReason.CORRECTION_FUEL_DIFFERS -> "Fueling differs"
    ExclusionReason.IGNITION_DIFFERS -> "Ignition differs"
    ExclusionReason.VE_DIFFERS -> "VE differs"
    else -> null
}

data class ExcludedRevision(
    val number: Int,
    val reason: ExclusionReason,
)

private const val READING_LOGS = "Reading logs…"
private val RANGE_DATE_FORMAT = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
private val RANGE_YEAR_FORMAT = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.ENGLISH)

private fun ClosedRange<LocalDate>.shortLabel(): String {
    val startText = start.format(if (start.year == endInclusive.year) RANGE_DATE_FORMAT else RANGE_YEAR_FORMAT)
    val endText = when {
        start == endInclusive -> return startText
        start.year != endInclusive.year -> endInclusive.format(RANGE_YEAR_FORMAT)
        start.month == endInclusive.month -> endInclusive.dayOfMonth.toString()
        else -> endInclusive.format(RANGE_DATE_FORMAT)
    }
    return "$startText – $endText"
}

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
    /** Auto-exclusion reasons (`BOOST_DIFFERS` / `FUEL_DIFFERS` / `SCALE_DIFFERS`) keyed by revision number for dialog badges. */
    internal val revisionExclusionReasons: Map<Int, ExclusionReason> = emptyMap(),
    /** Missing channels per selected log, aggregated as `(channelName, missingLogCount)`. */
    val missingChannelCounts: List<Pair<String, Int>> = emptyList(),
    /** Missing channels per available log id, for per-log flags in `ChangeLogsDialog`. */
    val missingChannelsByLogId: Map<String, List<String>> = emptyMap(),
    /** The ids this tool would pick automatically when no manual `ToolLogChoice` is active. */
    internal val defaultPickedIds: Set<String> = emptySet(),
    /** Count of eligible logs in the default scope (for single-log "Pick one of ..." wording). */
    private val defaultEligibleCount: Int = 0,
    private val onReload: () -> Unit = {},
    /** The revision "Import logs into…" files into: where new logs go. null for a car without revisions. */
    val importRevision: Int? = null,
    /** The revision the pooling compares with: the one on the car, else [defaultRevision]. */
    val referenceRevision: Int? = null,
    /** Revisions whose fueling maps are byte-identical to [referenceRevision]'s, itself included. */
    val sameFuelRevisions: Set<Int> = emptySet(),
    /** Revisions still being read before the pool is known; 0 when nothing is waited for. */
    val pendingRevisions: Int = 0,
    /** Log files are still being read, so [logs] may not be all of them. */
    val readingFiles: Boolean = false,
    /** How many logs a single-log tool could take of the default revision; 0 when that revision is not pooled. */
    private val ownEligibleCount: Int = 0,
    internal val rangeDefaults: ClosedRange<LocalDate>? = null,
    val range: ClosedRange<LocalDate>? = null,
    val narrowed: Boolean = false,
    val outsideRangeCount: Int = 0,
    internal val otherPlatform: Map<String, LogPlatformWarning> = emptyMap(),
    internal val stillAdapting: Set<String> = emptySet(),
    internal val outsideRange: Set<String> = emptySet(),
    internal val definitionPlatforms: Map<String, CalibrationPlatform> = emptyMap(),
    internal val choiceKey: String = tool,
    internal val choiceRevision: Int = defaultRevision ?: RevisionLogStore.UNASSIGNED_REVISION,
    internal val openRevision: Int? = defaultRevision,
    internal val autoImportedIds: Set<String> = emptySet(),
    internal val correctionExcluded: Set<String> = emptySet(),
    /** The open revision whose maps match the automatically selected correction source. */
    val matchingCorrectionParent: Int? = null,
    /** Picked logs that only one of [choiceKey] and [mirrorKeys] has ticked. */
    val tickedInOne: Int = 0,
    internal val mirrorKeys: List<String> = emptyList(),
    val pidOptimizerBlock: String? = null,
    val pidOptimizerPending: Boolean = false,
    internal val draftFuelDiffers: Boolean = false,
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

    /** Inline warning badges shown beside the logs summary ("Rev. 312 left out", "5 without tans"). */
    val leftOutBadges: List<String>
        get() = buildList {
            val picked = logs.mapTo(HashSet()) { it.id }
            val scopeLogs = if (scope.pools) available.values.asSequence().flatten()
                else available[defaultRevision].orEmpty().asSequence()
            val inScope = scopeLogs.map { it.id }.filterNot(outsideRange::contains).toSet()
            val wrongPlatformCount = otherPlatform.keys.count { it in inScope || it in picked }
            if (wrongPlatformCount > 0) add("$wrongPlatformCount on the wrong .ecu")
            if (excludedRevisions.size == 1) {
                val excluded = excludedRevisions.single()
                val suffix = excluded.reason.correctionLabel()?.let { " · $it" } ?: " left out"
                add("${revLabel(excluded.number)}$suffix")
            } else if (excludedRevisions.size > 1) {
                add("${excludedRevisions.size} revisions left out")
            }
            val adaptingCount = stillAdapting.count { it in inScope && it !in picked }
            if (adaptingCount > 0) add("$adaptingCount still adapting")
            for ((channel, count) in missingChannelCounts.take((2 - size).coerceAtLeast(0))) {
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
            val waiting = defaultEligibleCount
            val where = defaultRevision?.let(::revLabel) ?: "this car"
            return when {
                revisions.isEmpty() && readingFiles -> READING_LOGS
                revisions.isEmpty() && single && ownEligibleCount > 1 -> "Pick one of $where's $ownEligibleCount logs"
                revisions.isEmpty() && single && waiting > 1 -> "Pick one of $waiting logs"
                revisions.isEmpty() && unread.isNotEmpty() ->
                    "No logs in $where that $toolLabel reads. Not read: ${unreadNames()}. " +
                        "$toolLabel reads ${kinds.joinToString(", ") { it.label }}."
                revisions.isEmpty() && otherEcu.isNotEmpty() ->
                    "No logs in $where for this car's ECU. Not read: " +
                        otherEcu.take(3).joinToString(", ") { it.name } + " (${LogVerdicts.OTHER_ECU})"
                revisions.isEmpty() && available.values.any { it.isNotEmpty() } -> "No logs selected"
                revisions.isEmpty() && defaultRevision == null -> "No revision to read logs from"
                revisions.isEmpty() && everyRevision -> "No ${kinds.joinToString(" or ") { it.label }} logs yet"
                revisions.isEmpty() -> "No logs yet"
                narrowed && range != null && !range.isEmpty() -> "$n $noun · ${range.shortLabel()}"
                revisions.size == 1 -> "$n $noun from ${revLabel(revisions.single())}"
                else -> "$n $noun · ${revisions.size} revisions"
            }
        }
}

/** The tools that read a car's logs, for the keys of [LogChoices] and the "Used by" list of a log. */
enum class LogTool(
    val key: String,
    val consumer: LogConsumer,
    /** The tool reads one log, not all of a revision's (Dual Injection's PFI log). */
    val single: Boolean = false,
    /** The revisions the tool reads from until the user picks; see [scope] with a family for the one that differs. */
    val scope: LogScope = LogScope.THIS_REVISION,
    /** The tool's reader merges its files and takes one pressure scale for them all, so it pools one scale only. */
    val oneScale: Boolean = false,
) {
    LDRPID("ldrpid", LogConsumer.LDRPID, scope = LogScope.AGREEING_REVISIONS, oneScale = true),
    VE_MODEL("ve-model", LogConsumer.OPTIMIZER, scope = LogScope.ON_THE_CAR, oneScale = true),
    FUEL_TRIM("fuel-trim", LogConsumer.FUEL_TRIM, scope = LogScope.SINCE_FUEL_CHANGE),
    PLSOL("plsol", LogConsumer.PLSOL, scope = LogScope.AGREEING_REVISIONS),
    /** The MAF page's ME7 logs: what was ticked for Closed Loop and for Open Loop, before the two became one page. */
    MAF("closed-loop", LogConsumer.CLOSED_LOOP, scope = LogScope.ON_THE_CAR),
    // A wideband log says nothing about the BIN it was recorded on.
    OPEN_LOOP_AFR("open-loop-afr", LogConsumer.OPEN_LOOP_AFR, scope = LogScope.EVERY_REVISION),
    LAMBDA_TARGET("lambda-target", LogConsumer.SIMULATOR, scope = LogScope.ON_THE_CAR),
    KFVPDKSD("kfvpdksd", LogConsumer.KFVPDKSD, scope = LogScope.AGREEING_REVISIONS, oneScale = true),
    WDKUGDN("wdkugdn", LogConsumer.WDKUGDN),
    DUAL_INJECTION("dual-injection", LogConsumer.DUAL_INJECTION, single = true, scope = LogScope.SINCE_FUEL_CHANGE),
    FKKVS("fkkvs", LogConsumer.FKKVS, scope = LogScope.ON_THE_CAR),
    KFZW("kfzw", LogConsumer.KFZW_KNOCK, scope = LogScope.ON_THE_CAR),
    INTAKE_TEMP("intake-temp", LogConsumer.INTAKE_TEMP, scope = LogScope.AGREEING_REVISIONS),
    GEARS("gears", LogConsumer.GEARS, scope = LogScope.EVERY_REVISION),
    SIMULATOR("simulator", LogConsumer.SIMULATOR),
    PID_GAINS("pid-gains", LogConsumer.LDRPID, scope = LogScope.ON_THE_CAR, oneScale = true);

    val choiceKey: String get() = if (this == PID_GAINS) LDRPID.key else key

    /** The other stored name whose ticks the tool reads and writes too. */
    val mirrorKeys: List<String> get() = if (this == MAF) listOf("open-loop") else emptyList()

    val label: String
        get() = when (this) {
            OPEN_LOOP_AFR -> "${CalibrationStepId.MAF.label} (Zeitronix)"
            SIMULATOR -> "Simulate"
            PID_GAINS -> "PID gains"
            else -> requireNotNull(step()).label
        }

    fun labelFor(family: EcuPlatform, tables: List<Pair<TableDefinition, Map3d>>): String =
        if (this == DUAL_INJECTION && !EcuModules.forPlatform(family).workflow.offersStep(CalibrationStepId.PFI_SHARE, tables)) {
            CalibrationStepId.INJECTORS.label
        } else {
            label
        }

    /** The tool reads the logs of every revision unless the user picked some. */
    val everyRevision: Boolean get() = scope == LogScope.EVERY_REVISION

    fun appliesTo(family: EcuPlatform): Boolean {
        val module = EcuModules.forPlatform(family)
        // VE Model reads the Optimizer's kind of log, and only a family with the step has the tool.
        return module.logs.supportsConsumer(consumer) &&
            (this != VE_MODEL || module.workflow.calibrationGroups.any { CalibrationStepId.VE_MODEL in it.steps }) &&
            (this != LAMBDA_TARGET || module.workflow.calibrationGroups.any { CalibrationStepId.LAMBDA_TARGET in it.steps })
    }

    /** The kinds this tool's parser reads for a car of [family]: delegated to the family's [ecu.api.EcuLogAdapter]. */
    fun kinds(family: EcuPlatform): Set<LogKind> =
        EcuModules.forPlatform(family).logs.supportedLogKinds(consumer)

    /** [scope] on [family]: Boost Request follows the fuel maps where they are map-switched (MED17). */
    fun scope(family: EcuPlatform): LogScope =
        if (this == PLSOL && EcuModules.forPlatform(family).workflow.capabilities.hasDs1FlexMapSwitch) {
            LogScope.SINCE_FUEL_CHANGE
        } else {
            scope
        }

    /** The calibration step where this tool lives, or null when it lives in Simulate. */
    fun step(): CalibrationStepId? = when (this) {
        LDRPID, PID_GAINS -> CalibrationStepId.BOOST_CONTROL
        VE_MODEL -> CalibrationStepId.VE_MODEL
        FUEL_TRIM -> CalibrationStepId.FUEL_TRIM
        PLSOL -> CalibrationStepId.BOOST_REQUEST
        MAF, OPEN_LOOP_AFR -> CalibrationStepId.MAF
        LAMBDA_TARGET -> CalibrationStepId.LAMBDA_TARGET
        KFVPDKSD -> CalibrationStepId.THROTTLE_HANDOFF
        WDKUGDN -> CalibrationStepId.ALPHA_N
        DUAL_INJECTION -> CalibrationStepId.PFI_SHARE
        FKKVS -> CalibrationStepId.INJECTORS
        KFZW -> CalibrationStepId.TORQUE_TIMING
        INTAKE_TEMP -> CalibrationStepId.INTAKE_TEMP
        GEARS -> CalibrationStepId.WHEELS_GEARS
        SIMULATOR -> null
    }

    /** The view inside [step] that this tool opens on, when the step holds more than one. */
    fun stepView(): String? = when (this) {
        KFZW -> "Knock"
        PID_GAINS -> label
        else -> null
    }
}

/**
 * The step a log tool links to. On a definition without PFI Share, the Dual injection link opens Injectors.
 */
internal fun LogTool.destinationStep(family: EcuPlatform, tables: List<Pair<TableDefinition, Map3d>>): CalibrationStepId? {
    val step = step()
    return if (step == CalibrationStepId.PFI_SHARE &&
        !EcuModules.forPlatform(family).workflow.offersStep(step, tables)
    ) CalibrationStepId.INJECTORS else step
}

fun NavigationState.openTool(tool: LogTool, tables: List<Pair<TableDefinition, Map3d>>) {
    val step = tool.destinationStep(ecuPlatform, tables)
    when {
        step == null -> openCarSection(CarSection.Simulate)
        tool.step() == CalibrationStepId.PFI_SHARE && step == CalibrationStepId.INJECTORS ->
            openStep(CalibrationStepId.INJECTORS, DUAL_INJECTION_VIEW)
        else -> openStep(step, tool.stepView())
    }
}

/** What [tool] of [car] reads now, outside composition (the same rule [rememberToolLogs] uses). */
fun resolveToolLogs(
    car: Car,
    tool: LogTool,
    logLibrary: CarLogLibraryRepository,
    definitionPlatforms: Map<String, CalibrationPlatform> = emptyMap(),
    /** The open draft's fuel maps are not its parent's: the automatic logs of a fueling correction are left out. */
    draftFuelDiffers: Boolean = false,
): ToolLogs {
    val scope = tool.scope(car.family)

    val kinds = tool.kinds(car.family)
    val openRevision = logLibrary.defaultRevision(car)?.number
    val markedRevision = logLibrary.onTheCar(car)?.number
    val reference = markedRevision ?: openRevision
    val listing = logLibrary.listCarCached(car)
    val all = listing.byRevision.mapValues { (_, v) -> v.filter { it.facts.kind in kinds } }
    val toolLogs = all.toSortedMap().values.flatten()
    val sameEcuByRev = all.mapValues { (_, list) -> list.filterNot { LogVerdicts.otherEcu(car, it.facts) } }
    val snapshot = logLibrary.analysisSnapshot(car)
    val canFallBack = snapshot.ready && (tool == LogTool.VE_MODEL || tool == LogTool.PID_GAINS)
    val fallback = if (canFallBack && markedRevision == null && sameEcuByRev[openRevision].isNullOrEmpty()) {
        car.revisions.asSequence().map { it.number }.filter {
            it !in snapshot.boostDiffersRevisions && !sameEcuByRev[it].isNullOrEmpty()
        }.maxOrNull()
    } else null
    val default = if (scope == LogScope.ON_THE_CAR) {
        markedRevision ?: fallback ?: openRevision
    } else openRevision
    // Not the fallback: it is known only once the revisions are compared, and a pick made before that must stay.
    val choiceRevision = (if (scope == LogScope.ON_THE_CAR && tool != LogTool.PID_GAINS) reference else openRevision)
        ?: RevisionLogStore.UNASSIGNED_REVISION
    val correctionGroup = when (tool) {
        LogTool.MAF, LogTool.FKKVS -> CorrectionMapGroup.FUELING
        LogTool.KFZW -> CorrectionMapGroup.IGNITION
        LogTool.VE_MODEL -> CorrectionMapGroup.VE
        LogTool.PID_GAINS -> CorrectionMapGroup.PID_GAINS
        else -> null
    }
    // A pick made with another revision open would correct this one's maps with what that one's already hold.
    fun outlived(pick: CarLogLibraryRepository.ToolLogChoice): Boolean {
        val made = pick.openRevision ?: return false
        val group = correctionGroup?.takeIf { it != CorrectionMapGroup.PID_GAINS } ?: return false
        if (made == openRevision) return false
        if (!snapshot.ready || snapshot.definitionsPending) return true
        val maps = snapshot.correctionFingerprints[group].orEmpty()
        val then = maps[made] ?: return false
        val now = maps[openRevision] ?: return false
        return then != now
    }
    val choices = (listOf(tool.choiceKey) + tool.mirrorKeys).map { key ->
        logLibrary.getChoice(car.id, key)?.takeIf { it.defaultRevision == choiceRevision && !outlived(it) }
    }
    val choice = choices.filterNotNull().firstOrNull()

    val zone = ZoneId.systemDefault()
    val rangeDefaults = if (scope.pools) LogRange.defaults(car, listing.byRevision.values.flatten(), zone) else null
    val range = rangeDefaults?.let { LogRange.resolve(car.logRange, it) }
    val revision5120 = logLibrary.resolvedRevisionHack5120(car)
    val otherPlatform = snapshot.platformWarnings(car.family, all, revision5120)
    val stillAdapting = if (scope != LogScope.THIS_REVISION) {
        toolLogs.mapNotNullTo(HashSet()) { it.id.takeIf(snapshot.stillAdapting::contains) }
    } else {
        emptySet()
    }
    val outsideDateRange = toolLogs.filterNot { LogRange.inRange(it, range, zone) }.mapTo(HashSet()) { it.id }

    val comparesCorrection = correctionGroup != null && default != null && openRevision != null &&
        default != openRevision && !sameEcuByRev[default].isNullOrEmpty()
    val checkingCorrection = comparesCorrection && (!snapshot.ready || snapshot.definitionsPending)
    val correctionFingerprints = snapshot.correctionFingerprints[correctionGroup].orEmpty()
    val sourceFingerprint = correctionFingerprints[default]
    val openFingerprint = correctionFingerprints[openRevision]
    val matchingCorrectionParent = openRevision.takeIf {
        tool != LogTool.PID_GAINS && choice == null && comparesCorrection && !checkingCorrection &&
            sourceFingerprint != null && sourceFingerprint == openFingerprint
    }
    val correctionDiffers = comparesCorrection && !checkingCorrection &&
        sourceFingerprint != null && openFingerprint != null && sourceFingerprint != openFingerprint
    // A draft that moved a fuel map has taken the error of the automatic logs out once already.
    val draftExcludesAutomatic = correctionGroup == CorrectionMapGroup.FUELING && draftFuelDiffers
    val correctionReason = if (correctionDiffers || draftExcludesAutomatic) when (correctionGroup) {
        CorrectionMapGroup.FUELING -> ExclusionReason.CORRECTION_FUEL_DIFFERS
        CorrectionMapGroup.IGNITION -> ExclusionReason.IGNITION_DIFFERS
        CorrectionMapGroup.VE -> ExclusionReason.VE_DIFFERS
        else -> null
    } else null
    val correctionExcluded = when {
        draftExcludesAutomatic -> toolLogs.mapTo(HashSet()) { it.id }
        tool != LogTool.PID_GAINS && (checkingCorrection || correctionReason != null) ->
            sameEcuByRev[default].orEmpty().mapTo(HashSet()) { it.id }
        else -> emptySet()
    }

    // Fuel Trim corrects the open file's maps. Logs that ran other fueling than that file are left to a pick by hand,
    // whatever is on the car: what they measured is corrected there already, or does not fit it.
    val fueling = snapshot.correctionFingerprints[CorrectionMapGroup.FUELING].orEmpty()
    val fuelOtherThanOpen: Set<Int> = if (tool == LogTool.FUEL_TRIM) {
        fueling[openRevision]?.let { open -> fueling.filterValues { it != open }.keys }.orEmpty()
    } else emptySet()

    val autoExclusionReasons = LinkedHashMap<Int, ExclusionReason>()
    if (default != null && correctionReason != null) autoExclusionReasons[default] = correctionReason
    val defaultRevisions: Set<Int> = when (scope) {
        LogScope.THIS_REVISION, LogScope.ON_THE_CAR -> setOfNotNull(default)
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
                val otherScale =
                    if (tool.oneScale) {
                        val comparable = sameEcuByRev.mapValues { (_, files) ->
                            files.filterNot { it.id in otherPlatform }.ifEmpty { files }
                        }
                        otherScaleRevisions(revision5120, default, comparable, snapshot.halfScale)
                    } else emptySet()
                for (rev in otherScale) autoExclusionReasons.putIfAbsent(rev, ExclusionReason.SCALE_DIFFERS)
                // Logs filed before the car had a BIN belong to no revision: nothing says they agree.
                sameEcuByRev.keys
                    .filter { it != RevisionLogStore.UNASSIGNED_REVISION && it !in differs && it !in otherScale }
                    .toSet()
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
                for (rev in fuelOtherThanOpen) {
                    if (sameEcuByRev[rev].orEmpty().isNotEmpty()) {
                        autoExclusionReasons.putIfAbsent(rev, ExclusionReason.CORRECTION_FUEL_DIFFERS)
                    }
                }
                sameEcuByRev.keys.filter { it in agreeing && it !in fuelOtherThanOpen }.toSet()
            }
        }
    }

    val candidates = sameEcuByRev.toSortedMap().filterKeys { it in defaultRevisions }.values.flatten()
    val autoExcluded = automaticLogExclusions(otherPlatform, outsideDateRange + stillAdapting + correctionExcluded)
    val defaultEligibleLogs = candidates.filterNot { it.id in autoExcluded }
    // A single-log tool prefers the default revision within the eligible pool.
    val own = defaultEligibleLogs.filter { it.revision == default }
    val defaultLogs = if (!tool.single) {
        defaultEligibleLogs
    } else {
        own.ifEmpty { defaultEligibleLogs }.takeIf { it.size == 1 }.orEmpty()
    }
    val defaultPickedIds = defaultLogs.map { it.id }.toSet()

    // Each stored name's ticks on their own: one picked by hand does not bring back the other's automatic logs.
    val ticks = choices.map { picked ->
        picked?.let { it.ids - (it.autoImportedIds intersect autoExcluded) } ?: defaultPickedIds
    }
    val selected = if (choice != null) {
        val included = ticks.flatten().toSet()
        toolLogs.filter { it.id in included }
    } else defaultLogs
    val tickedInOne = if (choice == null || ticks.size < 2) 0
        else selected.count { log -> ticks.any { log.id !in it } }
    val selectedIds = selected.mapTo(HashSet()) { it.id }
    val comparePidGains = tool == LogTool.PID_GAINS && selected.isNotEmpty() &&
        (choice == null || selectedIds.all { it in choice.autoImportedIds })
    val pidOptimizerPending = comparePidGains && checkingCorrection
    val pidOptimizerBlock = when {
        pidOptimizerPending -> "Checking gain maps…"
        comparePidGains && correctionDiffers -> "${revLabel(checkNotNull(default))} · Gains differ"
        else -> null
    }

    // A single-log tool reads one log whatever the scope, and before the analysis is in nothing is left out yet.
    val pooled = scope == LogScope.AGREEING_REVISIONS || scope == LogScope.SINCE_FUEL_CHANGE
    val excludedRevisions: List<ExcludedRevision> = if (pooled && !tool.single && (choice != null || snapshot.ready)) {
        sameEcuByRev.entries
            .filter { (rev, list) ->
                val reason = autoExclusionReasons[rev] ?: ExclusionReason.LEFT_OUT
                rev != RevisionLogStore.UNASSIGNED_REVISION && list.none { it.id in selectedIds } && list.any { log ->
                    log.id !in outsideDateRange &&
                        (reason != ExclusionReason.LEFT_OUT || log.id !in stillAdapting) &&
                        (reason == ExclusionReason.FUEL_DIFFERS || log.id !in otherPlatform)
                }
            }
            .sortedByDescending { it.key }
            .map { (rev, _) -> ExcludedRevision(rev, autoExclusionReasons[rev] ?: ExclusionReason.LEFT_OUT) }
    } else if (default != null && correctionReason != null && sameEcuByRev[default].orEmpty().none { it.id in selectedIds }) {
        listOf(ExcludedRevision(default, correctionReason))
    } else {
        emptyList()
    }

    // Open loop corrects only against a wideband reading; without a wideband log its columns are not asked for.
    val openLoopToo = tool == LogTool.MAF &&
        listing.byRevision.values.any { list -> list.any { it.facts.kind == LogKind.WIDEBAND_CSV } }
    val settings = if (logLibrary is StoreCarLogLibraryRepository) {
        logLibrary.effectiveSettingsFor(car)
    } else {
        ProfileCatalog.effectiveSettingsFor(car, ProfileCatalog.bundledProfiles, emptyList())
    }
    val headerConfig = LogChannelCheck.headerConfigFor(settings)
    val missingByLogId = LinkedHashMap<String, List<String>>()
    for ((_, revLogs) in all) {
        for (log in revLogs) {
            val missing = if (tool == LogTool.VE_MODEL) {
                LogChannelCheck.missingVeModelChannels(car, log, headerConfig)
            } else {
                val platform = car.definitionFor(log.revision)?.id?.let(definitionPlatforms::get)
                listOfNotNull(tool.consumer, LogConsumer.OPEN_LOOP.takeIf { openLoopToo })
                    .flatMap { LogChannelCheck.missingChannels(car, it, log, headerConfig, platform) }.distinct()
            }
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
    val waiting = scope == LogScope.AGREEING_REVISIONS && !snapshot.ready ||
        scope == LogScope.SINCE_FUEL_CHANGE && (!snapshot.ready || snapshot.definitionsPending)
    val withLogs = sameEcuByRev.filter { (rev, list) -> rev != RevisionLogStore.UNASSIGNED_REVISION && list.isNotEmpty() }.keys
    // Nothing to wait for when no other revision has a log to add.
    val pendingRevisions = when {
        choice != null -> 0
        checkingCorrection && tool != LogTool.PID_GAINS -> 1
        waiting && withLogs.any { it != default } -> withLogs.size
        else -> 0
    }

    val screenKinds = LogTool.entries
        .filter { it == tool || (tool.step() != null && it.step() == tool.step()) }
        .filter { it.appliesTo(car.family) }
        .flatMapTo(HashSet()) { it.kinds(car.family) }
    val unread = default?.let { listing.byRevision[it] }.orEmpty().filter { it.facts.kind !in screenKinds }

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
        reloads = logLibrary.reloadCount(car.id, tool.choiceKey),
        toolLabel = tool.label,
        unread = unread,
        otherEcu = otherEcu,
        scope = scope,
        excludedRevisions = excludedRevisions,
        revisionExclusionReasons = autoExclusionReasons,
        missingChannelCounts = missingChannelCounts,
        missingChannelsByLogId = missingByLogId,
        defaultPickedIds = defaultPickedIds,
        defaultEligibleCount = defaultEligibleLogs.size,
        onReload = { logLibrary.bumpReload(car.id, tool.choiceKey) },
        importRevision = CarLogLibraryRepository.logTarget(car, listing)?.number,
        referenceRevision = reference,
        sameFuelRevisions = snapshot.fuelAgreeingRevisions.orEmpty() + listOfNotNull(reference),
        pendingRevisions = pendingRevisions,
        readingFiles = listing.unread.isNotEmpty(),
        ownEligibleCount = own.size,
        rangeDefaults = rangeDefaults,
        range = range,
        narrowed = rangeDefaults != null && car.logRange != null && range != rangeDefaults,
        outsideRangeCount = candidates.count { it.id in outsideDateRange },
        otherPlatform = otherPlatform,
        stillAdapting = stillAdapting,
        outsideRange = outsideDateRange,
        definitionPlatforms = definitionPlatforms,
        choiceKey = tool.choiceKey,
        choiceRevision = choiceRevision,
        openRevision = openRevision,
        // Automatic only where no name's pick ticked it by hand.
        autoImportedIds = choices.filterNotNull().flatMapTo(HashSet()) { it.autoImportedIds } -
            choices.filterNotNull().flatMapTo(HashSet()) { it.ids - it.autoImportedIds },
        correctionExcluded = correctionExcluded,
        matchingCorrectionParent = matchingCorrectionParent,
        tickedInOne = tickedInOne,
        mirrorKeys = tool.mirrorKeys,
        pidOptimizerBlock = pidOptimizerBlock,
        pidOptimizerPending = pidOptimizerPending,
        draftFuelDiffers = draftExcludesAutomatic,
    )
}

/**
 * The revisions with a log at another pressure scale than [default]'s. A scale is what the files themselves tell
 * ([halfScale]); a revision whose files do not tell has its 5120 setting's.
 */
private fun otherScaleRevisions(
    revisionHack5120: Map<Int, Boolean>,
    default: Int?,
    logsByRevision: Map<Int, List<StoredLog>>,
    halfScale: Map<String, Boolean>,
): Set<Int> {
    val own = default?.let { logsByRevision[it] }.orEmpty().mapNotNull { halfScale[it.id] }
    val half = if (own.isEmpty()) revisionHack5120[default ?: RevisionLogStore.UNASSIGNED_REVISION] ?: return emptySet()
        else own.count { it } * 2 > own.size
    return logsByRevision.filter { (revision, logs) ->
        revision != default && logs.isNotEmpty() &&
            logs.mapNotNull { halfScale[it.id] }.ifEmpty { listOfNotNull(revisionHack5120[revision]) }.any { it != half }
    }.keys
}

/** [rememberToolLogs] for [tool] with the kinds it reads for the open car's family. */
@Composable
fun rememberToolLogs(tool: LogTool, draftFuelDiffers: Boolean = false): ToolLogs? {
    val projectRepo = rememberAppProjectRepository()
    val logLibrary = rememberCarLogLibrary()
    val car by projectRepo.openCar.collectAsState()
    val current = car ?: return null
    val changes by logLibrary.changes.collectAsState()
    val calibration by rememberCalibrationRepository().state.collectAsState()
    val definitionPlatforms = calibration.definitionPlatforms
    val choice = logLibrary.getChoice(current.id, tool.choiceKey)
    val default = logLibrary.defaultRevision(current)?.number
    val mirrored = tool.mirrorKeys.map { logLibrary.getChoice(current.id, it) }
    val reloads = logLibrary.reloadCount(current.id, tool.choiceKey)
    return remember(current, changes, choice, mirrored, default, tool, reloads, logLibrary, definitionPlatforms, draftFuelDiffers) {
        resolveToolLogs(current, tool, logLibrary, definitionPlatforms, draftFuelDiffers)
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
    val revision = logs.importRevision
    // Open Loop shows two bars (ME7 log, Zeitronix log): the second has its own tags.
    val tag = if (logs.tool == LogTool.OPEN_LOOP_AFR.key) "tool-logs-afr" else "tool-logs"
    val hasAnyAvailable = logs.logs.isNotEmpty() || logs.available.values.any { it.isNotEmpty() }

    // Stationary header (#370): when logs are available, action links lead the row ahead of the
    // summary text (which grows when late facts arrive), pending text, and left-out badges, so
    // Change logs / Import / Reload never move under a click while background analysis finishes.
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val summaryText = logs.label + (facts?.let { " · $it" } ?: "")
        @Composable
        fun SummaryLabel() {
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
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (!hasAnyAvailable) {
                SummaryLabel()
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
            if (hasAnyAvailable) {
                SummaryLabel()
            }

            // With no log to show yet, the summary itself says the files are being read.
            val pending = when {
                logs.readingFiles -> READING_LOGS.takeIf { logs.logs.isNotEmpty() }
                logs.pendingRevisions > 0 ->
                    "Reading ${logs.pendingRevisions} ${if (logs.pendingRevisions == 1) "revision" else "revisions"}…"
                else -> null
            }
            if (pending != null) {
                Text(
                    text = pending,
                    style = typo.bodySmall,
                    color = colors.text3,
                    modifier = Modifier.testTag("$tag-pending"),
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
 * Imports [files] into R[revision]. In a custom selection, same-ECU imports follow the page's per-log exclusions as
 * they are analysed. A single-log tool keeps its pick because a second id would leave it reading none, and so does a
 * tool that reads the open revision alone when the files went to another one.
 */
internal fun importInto(
    logs: ToolLogs,
    revision: Int,
    files: List<File>,
    logLibrary: CarLogLibraryRepository,
): List<ImportResult> {
    val results = logLibrary.import(logs.car, revision, files)
    val added = results.importedFor(logs.car)
    if (logs.single || added.isEmpty()) return results
    if (logs.scope == LogScope.THIS_REVISION && revision != logs.choiceRevision) return results
    // Each name's pick takes the import on its own: a name without one reads the default logs, which the import
    // joins by itself, and another name's narrower pick must not take its place.
    for (key in listOf(logs.choiceKey) + logs.mirrorKeys) {
        val choice = logLibrary.getChoice(logs.car.id, key)?.takeIf { it.defaultRevision == logs.choiceRevision }
            ?: continue
        logLibrary.setChoice(
            logs.car.id,
            key,
            choice.copy(ids = choice.ids + added, autoImportedIds = choice.autoImportedIds + added),
        )
    }
    return results
}

private fun List<ImportResult>.importedFor(car: Car): List<String> = filterIsInstance<ImportResult.Imported>()
    .filterNot { LogVerdicts.otherEcu(car, it.log.facts) }
    .map { it.log.id }

@Composable
internal fun ChangeLogsDialog(logs: ToolLogs, onDismiss: () -> Unit) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val nav = LocalNavigationState.current
    val chooser = LocalFileChooser.current
    val logLibrary = rememberCarLogLibrary()
    val projectRepo = rememberAppProjectRepository()
    val car = logs.car
    val defaultRange = logs.rangeDefaults
    var dateRange by remember(car.id) { mutableStateOf(car.logRange) }
    var invalidDates by remember(car.id) { mutableStateOf(false) }
    var rangeError by remember(car.id) { mutableStateOf<String?>(null) }
    val dateChanged = defaultRange != null && dateRange != car.logRange
    val preview = if (dateChanged) {
        val tool = LogTool.entries.first { it.key == logs.tool }
        remember(logs, dateRange, logLibrary) {
            resolveToolLogs(car.copy(logRange = dateRange), tool, logLibrary, logs.definitionPlatforms, logs.draftFuelDiffers)
        }
    } else {
        logs
    }
    // What the tool reads now, which grows while revisions are still being read, with the user's own ticks over it.
    val current = preview.logs.map { it.id }.toSet()
    var importedHere by remember { mutableStateOf(emptySet<String>()) }
    var ticks by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    val ticked = ticks.filterValues { it }.keys
    val eligibleImports = importedHere - preview.otherPlatform.keys - preview.stillAdapting - preview.outsideRange - preview.correctionExcluded
    val withImports = current + eligibleImports
    // A single-log tool's pick replaces what it would read.
    val picked = if (logs.single && ticks.isNotEmpty()) ticked else withImports.filter { ticks[it] != false }.toSet() + ticked
    fun pick(next: Set<String>) {
        ticks = ticks + (next - picked).associateWith { true } + (picked - next).associateWith { false }
    }
    var messages by remember { mutableStateOf<List<String>>(emptyList()) }
    val changes by logLibrary.changes.collectAsState()

    // Re-read after an import made inside the dialog.
    val listing = remember(changes, car, logs.kinds) {
        logLibrary.listCarCached(car).byRevision.mapValues { (_, v) -> v.filter { it.facts.kind in logs.kinds } }
    }

    val unassignedNumber = RevisionLogStore.UNASSIGNED_REVISION
    val allRevsDesc = remember(car.revisions, listing[unassignedNumber]) {
        val unassigned = if (listing[unassignedNumber].orEmpty().isNotEmpty()) {
            listOf(Revision(unassignedNumber, "", binFileName = "", sourceFileName = "", createdAt = ""))
        } else emptyList()
        car.revisions.sortedByDescending { it.number } + unassigned
    }
    val visibleRevisions = remember(allRevsDesc, listing, logs.importRevision) {
        val withLogs = allRevsDesc.filter { listing[it.number].orEmpty().isNotEmpty() }
        if (withLogs.isNotEmpty()) withLogs
        else listOfNotNull(allRevsDesc.firstOrNull { it.number == logs.importRevision } ?: allRevsDesc.firstOrNull())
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
    val selectableAllIds = visibleLogs
        .filterNot { it.id in logs.otherPlatform || it.id in logs.stillAdapting }
        .let { regular -> regular.filterNot { LogVerdicts.otherEcu(car, it.facts) }.ifEmpty { regular } }
        .mapTo(HashSet()) { it.id }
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

            if (defaultRange != null) {
                LogDateFields(
                    defaults = defaultRange,
                    savedRange = car.logRange,
                    onChange = {
                        dateRange = it
                        invalidDates = false
                        rangeError = null
                    },
                    onInvalid = { invalidDates = true },
                )
            }

            rangeError?.let {
                Text(it, style = typo.bodySmall, color = colors.warn, modifier = Modifier.testTag("change-logs-range-error"))
            }

            if (!logs.single && visibleRevisions.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .testTag("change-logs-all"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RevisionCheckbox(
                        state = allState,
                        onClick = {
                            pick(if (allState == ToggleableState.On) emptySet() else selectableAllIds)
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
                    val revisionLabel = RevisionLogStore.revisionLabel(rev.number)
                    val files = listing[rev.number].orEmpty()
                    val special = files.filter { it.id in logs.otherPlatform || it.id in logs.stillAdapting }
                    val revLogs = files - special.toSet()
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
                        RevisionCheckbox(
                            state = revState,
                            onClick = {
                                if (logs.single) {
                                    if (revLogs.size == 1) {
                                        val id = revLogs.single().id
                                        pick(if (id in picked) emptySet() else setOf(id))
                                    } else {
                                        expandedRevs = if (isExpanded) expandedRevs - rev.number else expandedRevs + rev.number
                                    }
                                } else {
                                    val allIds = revLogs.map { it.id }.toSet()
                                    val sameEcu = revLogs.filterNot { LogVerdicts.otherEcu(car, it.facts) }.map { it.id }.toSet()
                                    val tickable = sameEcu.ifEmpty { allIds }
                                    pick(if (picked.containsAll(tickable)) picked - allIds else picked + tickable)
                                }
                            },
                            contentDescription = "$revisionLabel, ${revLogs.size} ${if (revLogs.size == 1) "log" else "logs"}",
                            modifier = Modifier.testTag("change-logs-rev-check-${rev.number}"),
                        )

                        FlowRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = revisionLabel,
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
                            val why = when (exclReason) {
                                ExclusionReason.BOOST_DIFFERS -> "Boost differs"
                                ExclusionReason.FUEL_DIFFERS -> "Fuel differs"
                                ExclusionReason.CORRECTION_FUEL_DIFFERS, ExclusionReason.IGNITION_DIFFERS,
                                ExclusionReason.VE_DIFFERS -> exclReason.correctionLabel()
                                ExclusionReason.SCALE_DIFFERS -> "5120 differs"
                                ExclusionReason.LEFT_OUT, null -> null
                            }
                            if (why != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    StatusDot(StatusKind.Warn, size = 7.dp)
                                    Text(why, style = typo.bodySmall, color = colors.text2)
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
                            contentDescription = if (isExpanded) "Hide $revisionLabel logs" else "Show $revisionLabel logs",
                            onClick = {
                                expandedRevs = if (isExpanded) expandedRevs - rev.number else expandedRevs + rev.number
                            },
                            modifier = Modifier.testTag("change-logs-expand-${rev.number}"),
                        )
                    }

                    val flagged = special.groupBy { logs.otherPlatform[it.id] }
                    for ((platform, group) in flagged) {
                        val name = if (platform == null) "$revisionLabel · first drive" else revisionLabel
                        LogExclusionRow(
                            label = name,
                            warning = platform?.label ?: "Still adapting",
                            files = group,
                            picked = picked,
                            single = logs.single,
                            testTag = "change-logs-${rev.number}-${platform?.name?.lowercase() ?: "still-adapting"}",
                            onPick = ::pick,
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
                                RevisionCheckbox(
                                    state = if (logChecked) ToggleableState.On else ToggleableState.Off,
                                    onClick = {
                                        pick(
                                            when {
                                                logChecked -> picked - log.id
                                                logs.single -> setOf(log.id)
                                                else -> picked + log.id
                                            },
                                        )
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
                                    if (log.id in preview.outsideRange) {
                                        Text("Outside date range", style = typo.bodySmall, color = colors.text2)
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
                            text = "Import logs into $revisionLabel…",
                            onClick = {
                                val files = chooser.openMultiple("Import logs into $revisionLabel")
                                if (files.isNotEmpty()) {
                                    val results = logLibrary.import(car, rev.number, files)
                                    messages = results.map { it.summary(rev.number) }
                                    if (!logs.single) {
                                        importedHere = importedHere + results.importedFor(car)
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
                if (logs.customised) {
                    TqQuietLink(
                        text = when (logs.scope) {
                            LogScope.THIS_REVISION, LogScope.ON_THE_CAR -> "Use ${logs.defaultRevision?.let(::revLabel) ?: "this car"}'s logs"
                            LogScope.EVERY_REVISION -> "Use every log"
                            LogScope.AGREEING_REVISIONS, LogScope.SINCE_FUEL_CHANGE -> "Use the default logs"
                        },
                        onClick = {
                            (listOf(logs.choiceKey) + logs.mirrorKeys).forEach { logLibrary.resetChoice(car.id, it) }
                            onDismiss()
                        },
                        underline = true,
                        modifier = Modifier.testTag("change-logs-reset"),
                    )
                    Spacer(Modifier.weight(1f))
                }
                TqOutlineButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    size = TqButtonSize.LARGE,
                    modifier = Modifier.testTag("change-logs-cancel"),
                )
                TqPrimaryButton(
                    text = "Apply",
                    onClick = {
                        // Nothing changed: leave the choice as it was, so a tool keeps pooling on its own.
                        if (dateChanged) {
                            val saved = runCatching { projectRepo.setLogRange(car.id, dateRange) }
                            if (saved.isFailure) {
                                rangeError = "Could not save log dates"
                                return@TqPrimaryButton
                            }
                        }
                        val automaticImports = logs.autoImportedIds + importedHere
                        val stillAutomatic = automaticImports - ticks.keys
                        val manuallyPickedImport = ticked.any { it in automaticImports }
                        val changedImports = stillAutomatic != logs.autoImportedIds
                        val confirmedPidLogs = logs.pidOptimizerBlock != null && ticked.isNotEmpty()
                        if (picked != current || manuallyPickedImport || confirmedPidLogs || (logs.customised && changedImports)) {
                            // A shared choice can go back to automatic only if every view would keep these ticks.
                            val matchesDefaults = picked == preview.defaultPickedIds && LogTool.entries
                                .filter { it.choiceKey == logs.choiceKey && it.key != logs.tool }
                                .all { tool ->
                                    resolveToolLogs(preview.car, tool, logLibrary, logs.definitionPlatforms, logs.draftFuelDiffers)
                                        .defaultPickedIds == picked
                                }
                            if (matchesDefaults && stillAutomatic.isEmpty() && !manuallyPickedImport && !confirmedPidLogs) {
                                (listOf(logs.choiceKey) + logs.mirrorKeys).forEach { logLibrary.resetChoice(car.id, it) }
                            } else {
                                val chosen = CarLogLibraryRepository.ToolLogChoice(
                                    logs.choiceRevision, picked + stillAutomatic, stillAutomatic, logs.openRevision,
                                )
                                (listOf(logs.choiceKey) + logs.mirrorKeys).forEach { logLibrary.setChoice(car.id, it, chosen) }
                            }
                        }
                        onDismiss()
                    },
                    size = TqButtonSize.LARGE,
                    enabled = !invalidDates && (picked.isNotEmpty() || dateChanged),
                    modifier = Modifier.testTag("change-logs-apply"),
                )
            }
        }
    }
}

/** A deliberately selectable group of logs which automatic selection leaves out. */
@Composable
private fun LogExclusionRow(
    label: String,
    warning: String,
    files: List<StoredLog>,
    picked: Set<String>,
    single: Boolean,
    testTag: String,
    onPick: (Set<String>) -> Unit,
) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val ids = files.mapTo(HashSet()) { it.id }
    val state = when {
        picked.containsAll(ids) -> ToggleableState.On
        picked.none { it in ids } -> ToggleableState.Off
        else -> ToggleableState.Indeterminate
    }
    var expanded by remember { mutableStateOf(single && files.size > 1) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 26.dp).heightIn(min = 44.dp).testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RevisionCheckbox(state, onClick = {
            when {
                state == ToggleableState.On -> onPick(picked - ids)
                single && files.size == 1 -> onPick(ids)
                single -> expanded = !expanded
                else -> onPick(picked + ids)
            }
        }, contentDescription = "$label, $warning", modifier = Modifier.testTag("$testTag-check"))
        Column(Modifier.weight(1f)) {
            Text(label, style = typo.labelMedium, color = colors.text)
            Text(warning, style = typo.bodySmall, color = colors.warn)
        }
        Text("${files.size} ${if (files.size == 1) "log" else "logs"}", style = typo.labelMedium, color = colors.text2)
        ExpandChevronButton(expanded, if (expanded) "Hide $warning logs" else "Show $warning logs", { expanded = !expanded })
    }
    if (expanded) {
        for (log in files) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 52.dp).heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RevisionCheckbox(
                    state = if (log.id in picked) ToggleableState.On else ToggleableState.Off,
                    onClick = {
                        onPick(when {
                            log.id in picked -> picked - log.id
                            single -> setOf(log.id)
                            else -> picked + log.id
                        })
                    },
                    contentDescription = log.name,
                    modifier = Modifier.testTag("change-logs-check-${log.id}"),
                )
                Text(log.name, style = typo.labelMedium, color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Material's three-state checkbox in the theme's colours, with the kit's keyboard focus ring. */
@Composable
private fun RevisionCheckbox(
    state: ToggleableState,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    TriStateCheckbox(
        state = state,
        onClick = onClick,
        interactionSource = interactionSource,
        colors = CheckboxDefaults.colors(
            checkedColor = colors.violet,
            checkmarkColor = colors.onAccent,
            uncheckedColor = colors.outlineBorder,
        ),
        modifier = modifier
            .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 4.dp)
            .semantics { this.contentDescription = contentDescription },
    )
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
