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
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.writer.BinWriter
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import ui.components.ChartSeries
import ui.components.LineChart
import java.util.Locale

/** Where "Changes for draft" are written: the BIN file and the label of its draft (null: none named), or why nothing can be written. */
internal sealed interface ChangesDestination {
    data class Bin(val file: java.io.File, val draftLabel: String?) : ChangesDestination
    data class Refused(val reason: String) : ChangesDestination
}

/**
 * The one place the changes plate learns where it writes. Today the BIN the app has open, with no
 * draft label; whoever adds drafts maps their write target onto [ChangesDestination] here.
 */
internal fun optimizerChangesDestination(): ChangesDestination {
    val file = BinFilePreferences.getStoredFile()
    return if (file.exists()) ChangesDestination.Bin(file, draftLabel = null)
    else ChangesDestination.Refused("ERROR: BIN file not found")
}

/**
 * The ECU family the Optimizer's chain is for. The only place the new chain code reads it: whoever
 * moves the app to the project's car swaps this one function.
 */
internal fun optimizerEcuFamily(): EcuPlatform = EcuPlatformPreference.platform

private val Mono = FontFamily.Monospace

/** The Optimizer's tab titles for a link's "Open map →". */
internal fun openMapTab(link: SignalChain.LinkId, hasVeTab: Boolean): String = when (link) {
    SignalChain.LinkId.BOOST -> "Boost Control"
    SignalChain.LinkId.VE -> if (hasVeTab) "VE Model" else "Calibration"
    SignalChain.LinkId.TORQUE, SignalChain.LinkId.PLSOL -> "Calibration"
}

/** The map names a family uses: MED17's KFMIOP/KFMIRL are KFLMIOP/KFLMIRL. */
internal fun mapLabelsFor(platform: EcuPlatform): (SignalChain.MapKey) -> String = { key ->
    when (key) {
        SignalChain.MapKey.KFMIOP -> ui.navigation.CalibrationTab.KFMIOP.labelFor(platform)
        SignalChain.MapKey.KFMIRL -> ui.navigation.CalibrationTab.KFMIRL.labelFor(platform)
        else -> key.name
    }
}

/**
 * The first Optimizer tab: the headline result, the chain with a card per checked link, the selected
 * link's chart, finding and fix, and the changes to write into the draft.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SignalChainTab(
    result: OptimizerCalculator.OptimizerResult?,
    platform: EcuPlatform,
    hasVeTab: Boolean,
    onOpenTab: (String) -> Unit
) {
    val labels = remember(platform) { mapLabelsFor(platform) }
    val outcome = remember(result, platform) {
        if (result == null) null else SignalChain.build(result, platform, labels)
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when {
            platform == EcuPlatform.MOTRONIC -> UnsupportedPlate(SignalChain.MOTRONIC_UNSUPPORTED)
            outcome is SignalChain.Outcome.Unsupported -> UnsupportedPlate(outcome.reason)
            outcome is SignalChain.Outcome.Ready -> ReadyChain(outcome.chain, result!!, hasVeTab, onOpenTab)
            else -> {
                SignalChain.structure(platform, labels)?.let { shape ->
                    ChainPlate(shape, selected = null, onSelect = {}, empty = if (outcome == null) NO_LOGS else NO_WOT)
                }
            }
        }
        if (result != null) {
            ChangesPlate(SignalChain.changes(result, labels))
        }
    }
}

internal const val NO_LOGS = "Load a log directory to see how many WOT rows each link gets right."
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
                    it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            textModifier = Modifier.testTag("opt-chain-limit-$i")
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
        Text(node.role, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AdaptedConnector(index: Int) {
    val color = MaterialTheme.colorScheme.outline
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
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (link.totalRows > 0) {
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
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
                if (logsLoaded) "No rows to check" else "no rows yet", fontFamily = Mono, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("opt-link-signals")
                )
            }
            Text(link.finding, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-link-finding"))

            val reference = MaterialTheme.colorScheme.onSurfaceVariant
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
                TextButton(
                    onClick = { onOpenTab(openMapTab(link.id, hasVeTab)) },
                    modifier = Modifier.testTag("opt-link-open")
                ) { Text("Open map →") }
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
private fun ChangesPlate(changes: List<SignalChain.Change>) {
    val checked = remember(changes) { mutableStateMapOf<SignalChain.MapKey, Boolean>() }
    var writeStatus by remember { mutableStateOf("") }
    val label = (optimizerChangesDestination() as? ChangesDestination.Bin)?.draftLabel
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
                Text("No corrections to write. Ensure maps are configured in Configuration tab.",
                    style = MaterialTheme.typography.bodyMedium)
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    Text("${change.delta.cellsModified} cells", fontFamily = Mono, fontSize = 12.sp)
                }
            }
            OptPrimaryButton(
                onClick = { showConfirm = true },
                enabled = writeCount > 0,
                modifier = Modifier.testTag("opt-export-write")
            ) {
                Text("Write $writeCount ${if (writeCount == 1) "map" else "maps"} to ${label ?: "draft"}")
            }
            if (showConfirm) {
                AlertDialog(
                    onDismissRequest = { showConfirm = false },
                    title = { Text("Confirm BIN Write") },
                    text = {
                        Column {
                            Text("About to write $writeCount map(s) to BIN.")
                            Text("$totalCells total cells will be modified.")
                            Spacer(Modifier.height(8.dp))
                            selected.forEach { Text("• ${it.name}: ${it.delta.cellsModified} cells") }
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Warning, contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Ensure you have a backup of your original BIN!", fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                    confirmButton = {
                        OptPrimaryButton(modifier = Modifier.testTag("opt-export-confirm"), onClick = {
                            showConfirm = false
                            writeStatus = writeChanges(selected)
                        }) { Text("Confirm Write") }
                    },
                    dismissButton = { OutlinedButton(onClick = { showConfirm = false }) { Text("Cancel") } }
                )
            }
            if (writeStatus.isNotEmpty()) {
                TaggedMessageRow(writeStatus, modifier = Modifier.padding(top = 4.dp).testTag("opt-export-status"))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp))
                Text("Always keep a backup of your original BIN file before writing!",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * Writes [selected] into the BIN the app has open (the one ExportTab wrote to) as one batch; the
 * status is what the screen shows.
 */
private fun writeChanges(selected: List<SignalChain.Change>): String {
    val binFile = when (val destination = optimizerChangesDestination()) {
        is ChangesDestination.Refused -> return destination.reason
        is ChangesDestination.Bin -> destination.file
    }
    return try {
        val writes = selected.mapNotNull { change ->
            val map = when (change.key) {
                SignalChain.MapKey.KFMIOP -> KfmiopPreferences.getSelectedMap()
                SignalChain.MapKey.KFMIRL -> KfmirlPreferences.getSelectedMap()
                SignalChain.MapKey.KFPBRK -> KfpbrkPreferences.getSelectedMap()
                SignalChain.MapKey.KFLDRL -> KfldrlPreferences.getSelectedMap()
                SignalChain.MapKey.KFLDIMX -> KfldimxPreferences.getSelectedMap()
            }
            map?.let { it.first to change.delta.suggested }
        }
        BinWriter.writeBatch(binFile, writes)
        "OK: ${writes.size} map(s) written to BIN successfully"
    } catch (e: Exception) {
        "ERROR: No maps written — ${e.message}"
    }
}
