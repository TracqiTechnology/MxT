package ui.screens.optimizer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.model.EcuPlatform
import data.project.draft.WriteTarget
import di.rememberBinWriteGateway
import di.rememberCalibrationRepository
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import ecu.registry.EcuModules
import ui.components.ChartSeries
import ui.components.tq.TqOutlineButton
import ui.theme.TqTheme
import ui.components.LineChart
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.navigation.currentCarContext
import java.util.Locale

/** The ECU family of the open car; the Optimizer is a car section, so the fallback is only for a screen drawn with no car. */
@Composable
internal fun optimizerEcuFamily(): EcuPlatform = currentCarContext().family

private val Mono: FontFamily @Composable get() = optMono

/** The Optimizer's tab titles for a link's "Open map →". */
internal fun openMapTab(link: SignalChain.LinkId, hasVeTab: Boolean): String = when (link) {
    SignalChain.LinkId.BOOST -> "Boost Control"
    SignalChain.LinkId.VE -> if (hasVeTab) "VE Model" else "Calibration"
    SignalChain.LinkId.TORQUE, SignalChain.LinkId.PLSOL -> "Calibration"
}

/** The map names a family uses: MED17's KFMIOP/KFMIRL are KFLMIOP/KFLMIRL. */
internal fun mapLabelsFor(platform: EcuPlatform): (SignalChain.MapKey) -> String = { key ->
    when (key) {
        SignalChain.MapKey.KFMIOP -> EcuModules.forPlatform(platform).workflow.nomenclature.kfmiopLabel
        SignalChain.MapKey.KFMIRL -> EcuModules.forPlatform(platform).workflow.nomenclature.kfmirlLabel
        else -> key.name
    }
}

/**
 * The message of a definition file that holds KFURL twice while the car's setup assigns neither. One text for every
 * place that says it (the notice above the tabs, the Details warning, the VE Model card, the exports, the report).
 */
internal const val KFURL_MUST_BE_ASSIGNED =
    "KFURL is defined twice in the definition file and no table is assigned in Setup. Assign one in Setup. " +
        "Until then KFPBRK is not suggested, and the PLSOL and VE figures and the prediction use the scalar KFURL setting, " +
        "not a table from the BIN."

/**
 * [this] with what depends on a KFURL table taken out: KFPBRK is fitted through the VE model, which reads KFURL, so
 * it is neither suggested nor offered to write or export while KFURL is defined twice and none is assigned. The
 * message is the first warning, so the report and the Details tab carry it too.
 */
internal fun OptimizerCalculator.OptimizerResult.withoutKfurlDependents(): OptimizerCalculator.OptimizerResult = copy(
    kfpbrkMultipliers = null,
    suggestedMaps = suggestedMaps.copy(kfpbrk = null),
    warnings = listOf("WARNING: $KFURL_MUST_BE_ASSIGNED") + warnings
)

/** "KFMIOP is not assigned in Setup." / "KFMIOP and KFPBRK are not assigned in Setup." */
internal fun unassignedSentence(maps: List<String>): String = when (maps.size) {
    0 -> ""
    1 -> "${maps[0]} is not assigned in Setup."
    else -> "${maps.dropLast(1).joinToString(", ")} and ${maps.last()} are not assigned in Setup."
}

/**
 * Why the Changes plate has no map to offer: the logs have no WOT rows, a map it covers is not assigned in Setup
 * (named), or no map's suggestion changes a cell. [unassigned] holds the maps Setup could assign that are not.
 */
internal fun emptyChangesReason(
    result: OptimizerCalculator.OptimizerResult?,
    unassigned: List<String>,
    kfurlDefinedTwice: Boolean,
    offersKfpbrk: Boolean
): String = when {
    result != null && result.wotEntries.isEmpty() -> "No corrections to write: these logs have no WOT rows."
    unassigned.isNotEmpty() -> "No corrections to write: ${unassignedSentence(unassigned)}"
    kfurlDefinedTwice && offersKfpbrk ->
        "No corrections to write: no map's suggestion changes a cell. KFPBRK is not suggested until a KFURL is assigned in Setup."
    else -> "No corrections to write: no map's suggestion changes a cell."
}

/**
 * The first Optimizer tab: the headline result, the chain with a card per checked link, the selected
 * link's chart, finding and fix, and the changes to write into the draft.
 *
 * [unassigned] names the maps Setup does not have assigned (the labels the car's family uses): with logs but no
 * analysis ([result] null, [logsPresent]) they are why there is none, and with a result they are why the Changes
 * plate can be empty.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SignalChainTab(
    result: OptimizerCalculator.OptimizerResult?,
    platform: EcuPlatform,
    hasVeTab: Boolean,
    onOpenTab: (String) -> Unit,
    kfurlDefinedTwice: Boolean = false,
    unassigned: List<SignalChain.MapKey> = emptyList(),
    logsPresent: Boolean = false,
    isLoading: Boolean = false,
    kfldimxConflicts: List<KfldimxAxisConflict>? = null,
    onWriteChanges: ((List<SignalChain.Change>, KfldimxAxisConflict?) -> String)? = null
) {
    val ecuModule = ecu.registry.EcuModules.forPlatform(platform)
    val optimizerSupported = ecuModule.optimizer.supported
    val labels = remember(platform) { mapLabelsFor(platform) }
    val outcome = remember(result, platform, kfurlDefinedTwice) {
        if (result == null) null else SignalChain.build(result, platform, labels, kfurlDefinedTwice)
    }
    val unassignedLabels = remember(unassigned, labels) { unassigned.map(labels) }
    // Logs the screen has but did not analyse because a map the analysis needs is not assigned.
    val notAnalysed = result == null && logsPresent && unassignedLabels.isNotEmpty() && optimizerSupported

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when {
            !optimizerSupported -> UnsupportedPlate(SignalChain.MOTRONIC_UNSUPPORTED)
            outcome is SignalChain.Outcome.Unsupported -> UnsupportedPlate(outcome.reason)
            outcome is SignalChain.Outcome.Ready -> ReadyChain(outcome.chain, result!!, hasVeTab, onOpenTab)
            else -> {
                SignalChain.structure(platform, labels)?.let { shape ->
                    val empty = when {
                        outcome != null -> NO_WOT
                        isLoading -> "Analysing logs…"
                        notAnalysed -> "Logs are loaded but not analysed: ${unassignedSentence(unassignedLabels)}"
                        else -> NO_LOGS
                    }
                    ChainPlate(shape, selected = null, onSelect = {}, empty = empty)
                }
            }
        }
        if (optimizerSupported && (result != null || notAnalysed)) {
            val resolvedConflicts: List<KfldimxAxisConflict>
            val writeAction: (List<SignalChain.Change>, KfldimxAxisConflict?) -> String
            if (kfldimxConflicts != null && onWriteChanges != null) {
                resolvedConflicts = kfldimxConflicts
                writeAction = onWriteChanges
            } else {
                val calibration = rememberCalibrationRepository()
                val binWriter = rememberBinWriteGateway()
                val calState by calibration.state.collectAsState()
                resolvedConflicts = kfldimxConflicts ?: remember(calState.tables, calState.mapSelectionVersion) {
                    calibration.findMap(CalibrationMapSlot.KFLDIMX)
                        ?.let { kfldimxAxisConflicts(calState.tables, it) }
                        .orEmpty()
                }
                writeAction = onWriteChanges ?: { selected, axis ->
                    writeChangesViaPorts(selected, axis, platform, calibration, binWriter)
                }
            }
            val changes = remember(result, labels, kfurlDefinedTwice) {
                result?.let { SignalChain.changes(it, labels, kfurlDefinedTwice) }.orEmpty()
            }
            ChangesPlate(
                changes,
                emptyReason = emptyChangesReason(
                    result,
                    unassignedLabels,
                    kfurlDefinedTwice,
                    offersKfpbrk = ecuModule.workflow.capabilities.hasKfpbrkVeModel &&
                        ecuModule.workflow.capabilities.has5120Hack && hasVeTab
                ),
                kfldimxAxis = result?.kfldimxAxis,
                kfldimxConflicts = resolvedConflicts,
                onWriteChanges = writeAction
            )
        }
    }
}

internal const val NO_LOGS = "No logs yet: import logs into the revision to see how many WOT rows each link gets right."
internal const val NO_WOT = "These logs have no WOT rows, so there is nothing to judge."

@Composable
private fun UnsupportedPlate(reason: String) {
    OptPlate {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Signal chain", style = MaterialTheme.typography.titleMedium)
            Text(reason, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-chain-unsupported"))
        }
    }
}

@Composable
private fun ReadyChain(
    chain: SignalChain.Chain,
    result: OptimizerCalculator.OptimizerResult,
    hasVeTab: Boolean,
    onOpenTab: (String) -> Unit
) {
    val firstFix = chain.links.firstOrNull { it.kicker == SignalChain.Kicker.FIX_FIRST } ?: chain.links.first()
    var selectedId by remember(chain) { mutableStateOf(firstFix.id) }
    val selected = chain.links.firstOrNull { it.id == selectedId } ?: firstFix

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ChainPlate(chain, selected = selected.id, onSelect = { selectedId = it }, empty = null)
        LinkPlate(selected, result, hasVeTab, onOpenTab)
    }
}

// ── The chain ────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainPlate(
    chain: SignalChain.Chain,
    selected: SignalChain.LinkId?,
    onSelect: (SignalChain.LinkId) -> Unit,
    empty: String?
) {
    OptPlate {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Signal chain", style = MaterialTheme.typography.titleMedium)
            chain.headline?.let {
                Text(it.text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("opt-chain-headline"))
            }
            empty?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-chain-empty"))
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                chain.nodes.forEachIndexed { i, node ->
                    NodeBox(node, i)
                    chain.steps.getOrNull(i)?.let { step ->
                        when (step) {
                            is SignalChain.Step.Checked ->
                                LinkCard(step.link, selected = step.link.id == selected, logsLoaded = chain.wotRows > 0, onClick = { onSelect(step.link.id) })
                            SignalChain.Step.Adapted -> AdaptedConnector(i)
                        }
                    }
                }
            }
            chain.adaptedNote?.let {
                Text(
                    it, style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text2,
                    modifier = Modifier.testTag("opt-chain-note")
                )
            }
            if (chain.limits.isNotEmpty()) {
                Text("Limits", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    chain.limits.forEachIndexed { i, limit ->
                        OptChip(
                            "${limit.name}: ${if (limit.ok) "OK" else "MAXED"} · ${limit.detail}",
                            if (limit.ok) OptTone.Ok else OptTone.Bad,
                            modifier = Modifier.testTag("opt-chain-limit-$i")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeBox(node: SignalChain.Node, index: Int) {
    Column(
        modifier = Modifier.widthIn(min = 84.dp).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            node.signal, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 14.sp,
            modifier = Modifier.testTag("opt-chain-node-$index")
        )
        Text(node.role, fontSize = 11.sp, color = TqTheme.colors.text2)
    }
}

@Composable
private fun AdaptedConnector(index: Int) {
    val color = TqTheme.colors.text3
    Canvas(modifier = Modifier.width(40.dp).height(36.dp).testTag("opt-chain-adapted-$index")) {
        drawLine(
            color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))
        )
    }
}

@Composable
private fun LinkCard(link: SignalChain.Link, selected: Boolean, logsLoaded: Boolean, onClick: () -> Unit) {
    val tone = when (link.kicker) {
        SignalChain.Kicker.FIX_FIRST -> OptTone.Bad
        SignalChain.Kicker.THEN -> OptTone.Warn
        null -> if (link.totalRows == 0) OptTone.Neutral else OptTone.Ok
    }
    val accent = optToneColor(tone)
    OptPlate(
        modifier = Modifier
            .widthIn(min = 196.dp, max = 260.dp)
            .semantics { this.selected = selected }
            .testTag("opt-chain-link-${link.id.name}"),
        highlighted = selected, compact = true, onClick = onClick,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()) {
            Text(link.title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            link.kicker?.let {
                OptKicker(
                    if (it == SignalChain.Kicker.FIX_FIRST) "Fix first" else "Then", tone,
                    modifier = Modifier.testTag("opt-chain-kicker-${link.id.name}")
                )
            }
        }
        Text(
            link.maps.joinToString(" · "), fontFamily = Mono, fontSize = 12.sp,
            color = TqTheme.colors.text2
        )
        if (link.totalRows > 0) {
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                    .background(TqTheme.colors.line)
            ) {
                Box(
                    Modifier.fillMaxHeight().fillMaxWidth((link.okPercent / 100.0).toFloat().coerceIn(0f, 1f))
                        .background(accent)
                )
            }
            Text(
                "${link.okPercentShown} % of ${link.totalRows} rows OK", fontFamily = Mono, fontSize = 12.sp,
                modifier = Modifier.testTag("opt-chain-ok-${link.id.name}")
            )
        } else {
            Text(
                link.unavailable ?: if (logsLoaded) "No rows to check" else "no rows yet", fontFamily = Mono, fontSize = 12.sp,
                color = TqTheme.colors.text2,
                modifier = Modifier.testTag("opt-chain-norows-${link.id.name}")
            )
        }
    }
}

// ── The selected link ────────────────────────────────────────────────

@Composable
private fun LinkPlate(
    link: SignalChain.Link,
    result: OptimizerCalculator.OptimizerResult,
    hasVeTab: Boolean,
    onOpenTab: (String) -> Unit
) {
    OptPlate(highlighted = true) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.testTag("opt-link-plate")) {
            Row(horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()) {
                Text(link.chartTitle, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("opt-link-title"))
                Text(
                    "${link.from} → ${link.to}, ${link.unit}", fontFamily = Mono, fontSize = 12.sp,
                    color = TqTheme.colors.text2, modifier = Modifier.testTag("opt-link-signals")
                )
            }
            Text(link.finding, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-link-finding"))
            // A link that is not judged has no chart, fix or details to show: only why.
            if (link.unavailable != null) return@Column

            val reference = optReferenceColor()
            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = link.series.map {
                        if (it.reference) ChartSeries(
                            it.name, it.points, reference, showLine = it.line, showPoints = !it.line, strokeWidth = 2f, dashed = it.line
                        ) else ChartSeries(it.name, it.points, optSeriesColor(), showLine = false, showPoints = true)
                    },
                    xAxisLabel = "RPM", yAxisLabel = link.unit,
                    modifier = Modifier.fillMaxWidth().height(300.dp)
                )
            }

            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()) {
                Text("Fix", fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    link.fixes.forEach { fix ->
                        Text(fixText(fix), fontFamily = Mono, fontSize = 13.sp, modifier = Modifier.testTag("opt-link-fix-${fix.key.name}"))
                    }
                    link.fixNote?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("opt-link-fixnote"))
                    }
                    if (link.fixes.isEmpty() && link.fixNote == null) {
                        Text("No change suggested for this link.", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("opt-link-fixnote"))
                    }
                }
                TqOutlineButton(
                    text = "Open map →",
                    onClick = { onOpenTab(openMapTab(link.id, hasVeTab)) },
                    small = true,
                    modifier = Modifier.testTag("opt-link-open")
                )
            }

            LinkDetails(link.id, result)
        }
    }
}

internal fun fixText(fix: SignalChain.Fix): String {
    val change = if (kotlin.math.abs(fix.averageChange) < 1.0) String.format(Locale.ROOT, "%+.3f", fix.averageChange)
    else String.format(Locale.ROOT, "%+.1f", fix.averageChange)
    val unit = if (fix.unit.isEmpty()) "" else " ${fix.unit}"
    return "${fix.name} · ${fix.cells} cells · average $change$unit"
}

// ── Changes for the draft ────────────────────────────────────────────

/** The maps the analysis offers, checked to write into the open BIN; a refusal shows as the writer's own reason. */
@Composable
private fun ChangesPlate(
    changes: List<SignalChain.Change>,
    emptyReason: String,
    kfldimxAxis: KfldimxAxisConflict? = null,
    kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    onWriteChanges: (List<SignalChain.Change>, KfldimxAxisConflict?) -> String
) {
    val checked = remember(changes) { mutableStateMapOf<SignalChain.MapKey, Boolean>() }
    var writeStatus by remember(changes) { mutableStateOf("") }
    val writeTarget = rememberWriteTarget()
    val label = (writeTarget as? WriteTarget.ToDraft)?.label
    val plate = if (label == null) "draft" else "$label draft"
    var showConfirm by remember { mutableStateOf(false) }
    fun isOn(change: SignalChain.Change) = checked[change.key] ?: true
    val selected = changes.filter { isOn(it) }
    val writeCount = selected.size
    val totalCells = selected.sumOf { it.delta.cellsModified }

    OptPlate {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Changes for $plate", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("opt-changes-title"))
            if (changes.isEmpty()) {
                Text(emptyReason, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-changes-empty"))
            }
            changes.forEach { change ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = isOn(change),
                        onCheckedChange = { checked[change.key] = it },
                        modifier = Modifier.testTag("opt-export-${change.key.name.lowercase()}")
                    )
                    Text(change.name, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                        modifier = Modifier.width(96.dp))
                    Text(change.reason, style = MaterialTheme.typography.bodySmall,
                        color = TqTheme.colors.text2, modifier = Modifier.weight(1f))
                    Text("${change.delta.cellsModified} cells", fontFamily = Mono, fontSize = 12.sp)
                }
            }
            if (changes.isNotEmpty()) {
                OptPrimaryButton(
                    text = "Write $writeCount ${if (writeCount == 1) "map" else "maps"}" + (label?.let { " to $it draft" } ?: ""),
                    onClick = { showConfirm = true },
                    enabled = writeCount > 0 && writeTarget.isWritable,
                    modifier = Modifier.testTag("opt-export-write")
                )
                WriteTargetNote(writeTarget)
            }
            if (showConfirm) {
                AlertDialog(
                    onDismissRequest = { showConfirm = false },
                    title = { Text("Confirm write to $plate") },
                    text = {
                        Column {
                            Text("About to write $writeCount map(s) to $plate.")
                            Text("$totalCells total cells will be modified.")
                            Spacer(Modifier.height(8.dp))
                            selected.forEach { Text("• ${it.name}: ${it.delta.cellsModified} cells") }
                            if (selected.any { it.key == SignalChain.MapKey.KFLDIMX }) {
                                kfldimxConflicts.forEach { conflict ->
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        conflict.writeWarning(writesOther = kfldimxAxis == conflict),
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.testTag("opt-export-kfldimx-axis-warning")
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Warning, contentDescription = null,
                                    tint = TqTheme.colors.bad, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Ensure you have a backup of your original BIN!", fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                    confirmButton = {
                        OptPrimaryButton(text = "Confirm Write", modifier = Modifier.testTag("opt-export-confirm"), onClick = {
                            showConfirm = false
                            writeStatus = onWriteChanges(selected, kfldimxAxis)
                        })
                    },
                    dismissButton = { TqOutlineButton(text = "Cancel", onClick = { showConfirm = false }) }
                )
            }
            if (writeStatus.isNotEmpty()) {
                TaggedMessageRow(writeStatus, modifier = Modifier.padding(top = 4.dp).testTag("opt-export-status"))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = TqTheme.colors.bad,
                    modifier = Modifier.size(16.dp))
                Text("Always keep a backup of your original BIN file before writing!",
                    style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.bad)
            }
        }
    }
}

/**
 * Standalone fallback write path when [SignalChainTab] is mounted directly without [OptimizerViewModel].
 */
private fun writeChangesViaPorts(
    selected: List<SignalChain.Change>,
    kfldimxAxis: KfldimxAxisConflict?,
    platform: EcuPlatform,
    calibration: CalibrationRepository,
    binWriter: BinWriteGateway
): String {
    val target = binWriter.resolveWriteTarget()
    if (target !is WriteTarget.ToDraft) return "ERROR: No maps written — " + (target as WriteTarget.Refused).reason
    if (!target.draft.binFile.exists()) return "ERROR: BIN file not found"
    val physics = ecu.registry.EcuModules.forPlatform(platform).physics
    val writes = selected.mapNotNull { change ->
        val map = when (change.key) {
            SignalChain.MapKey.KFMIOP -> calibration.findMap(CalibrationMapSlot.KFMIOP)
            SignalChain.MapKey.KFMIRL -> calibration.findMap(CalibrationMapSlot.KFMIRL)
            SignalChain.MapKey.KFPBRK -> calibration.findMap(CalibrationMapSlot.KFPBRK)
            SignalChain.MapKey.KFLDRL -> calibration.findMap(CalibrationMapSlot.KFLDRL)
            SignalChain.MapKey.KFLDIMX -> calibration.findMap(CalibrationMapSlot.KFLDIMX)
                ?.let { scaledKfldimx(it, kfldimxAxis) }
        }
        map?.let { (def, _) ->
            val toWrite = if (change.key == SignalChain.MapKey.KFMIOP) {
                physics.denormalizeKfmiopForWrite(change.delta.suggested, def)
            } else {
                change.delta.suggested
            }
            def to toWrite
        }
    }
    return when (val outcome = binWriter.writeBatchToDraft(writes)) {
        is BinWriteOutcome.Success -> "OK: ${writes.size} map(s) written to BIN successfully"
        is BinWriteOutcome.Error -> "ERROR: No maps written — ${outcome.message}"
    }
}
