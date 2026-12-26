package ui.screens.optimizer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import di.rememberOptimizerViewModel
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.*
import domain.model.simulator.Me7Simulator
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.PidGainOptimizationCard
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.*
import java.io.File

// ── Reusable icon-aware composables ──────────────────────────────────

/**
 * Section header combining a Material icon with a title.
 * Replaces the emoji-prefix pattern (e.g. "🎯 Title") throughout the UI.
 */
@Composable
internal fun IconSectionTitle(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(title, style = style)
    }
}

/** Sub-section header with icon — replaces "📊 Sub-title" patterns. */
@Composable
internal fun IconSubTitle(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.secondary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleSmall
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(title, style = style)
    }
}

/**
 * Status dot (check/cancel icon) — replaces 🟢 / 🔴 emoji circles.
 * Uses CheckCircle for OK, Cancel for error.
 */
@Composable
internal fun StatusDot(ok: Boolean, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Icon(
        imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Cancel,
        contentDescription = if (ok) "OK" else "Error",
        tint = if (ok) TqTheme.colors.ok else TqTheme.colors.bad,
        modifier = modifier.size(size)
    )
}

/**
 * 4-level quality indicator — replaces 🟢 / 🟡 / 🟠 / 🔴 in pull quality contexts.
 * level: 0=good, 1=noisy, 2=short, 3=incomplete
 */
@Composable
internal fun QualityDot(level: Int, modifier: Modifier = Modifier, size: Dp = 14.dp) {
    val (icon, color) = when (level) {
        0 -> Icons.Filled.CheckCircle to TqTheme.colors.ok
        1 -> Icons.Filled.Warning to TqTheme.colors.chart[8]
        2 -> Icons.Filled.RemoveCircle to TqTheme.colors.chart[0]
        else -> Icons.Filled.Cancel to TqTheme.colors.bad
    }
    Icon(imageVector = icon, contentDescription = null, tint = color, modifier = modifier.size(size))
}

/** Confidence indicator — replaces 🟢/🟡/🟠/⚪ in per-RPM table confidence columns. */
@Composable
internal fun ConfidenceDot(confidence: MapDelta.Confidence, modifier: Modifier = Modifier) {
    val (icon, color) = when (confidence) {
        MapDelta.Confidence.HIGH -> Icons.Filled.CheckCircle to TqTheme.colors.ok
        MapDelta.Confidence.MEDIUM -> Icons.Filled.Warning to TqTheme.colors.chart[8]
        MapDelta.Confidence.LOW -> Icons.Filled.RemoveCircle to TqTheme.colors.chart[0]
        MapDelta.Confidence.NONE -> Icons.Filled.RadioButtonUnchecked to MaterialTheme.colorScheme.outline
    }
    Icon(imageVector = icon, contentDescription = null, tint = color, modifier = modifier.size(14.dp))
}

/** Inline icon + text row for recommendation / info lines. */
@Composable
internal fun IconTextRow(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.secondary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodySmall
) {
    Row(verticalAlignment = Alignment.Top, modifier = modifier.padding(vertical = 1.dp)) {
        Icon(imageVector = icon, contentDescription = null, tint = tint,
            modifier = Modifier.size(14.dp).padding(top = 1.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, style = style)
    }
}


/**
 * Renders a domain-layer message string with the appropriate leading Material icon
 * based on a semantic tag prefix (WARNING:, ERROR:, INFO:, OK:, BOOST:, VE:).
 * Strips the prefix from the displayed text.
 */
@Composable
internal fun TaggedMessageRow(
    message: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    textColor: Color = MaterialTheme.colorScheme.onSurface
) {
    val (icon, tint, displayText) = when {
        message.startsWith("ERROR:") ->
            Triple(Icons.Filled.Cancel, TqTheme.colors.bad, message.removePrefix("ERROR:").trim())
        message.startsWith("WARNING:") ->
            Triple(Icons.Filled.Warning, TqTheme.colors.chart[0], message.removePrefix("WARNING:").trim())
        message.startsWith("INFO:") ->
            Triple(Icons.Filled.Info, MaterialTheme.colorScheme.primary, message.removePrefix("INFO:").trim())
        message.startsWith("OK:") ->
            Triple(Icons.Filled.CheckCircle, TqTheme.colors.ok, message.removePrefix("OK:").trim())
        message.startsWith("BOOST:") ->
            Triple(Icons.Filled.Bolt, MaterialTheme.colorScheme.secondary, message.removePrefix("BOOST:").trim())
        message.startsWith("VE:") ->
            Triple(Icons.Filled.BarChart, MaterialTheme.colorScheme.secondary, message.removePrefix("VE:").trim())
        else ->
            Triple(Icons.Filled.Info, MaterialTheme.colorScheme.secondary, message)
    }
    Row(verticalAlignment = Alignment.Top, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint,
            modifier = Modifier.size(16.dp).padding(top = 2.dp))
        Spacer(Modifier.width(6.dp))
        Text(displayText, style = style, color = textColor)
    }
}

/** "2 logs with WOT rows · 1488 WOT rows · 1021–6498 rpm", from the loaded data. */
internal fun optimizerSubtitle(r: OptimizerCalculator.OptimizerResult): String {
    val rpms = r.wotEntries.map { it.rpm }
    val logs = r.logSummaries.size.takeIf { it > 0 }?.let { "$it ${if (it == 1) "log" else "logs"} with WOT rows · " }.orEmpty()
    return "$logs${r.wotEntries.size} WOT rows · ${rpms.min().toInt()}–${rpms.max().toInt()} rpm"
}

/**
 * Returns a cellColorProvider lambda that maps [MapDelta.Confidence] to a tinted background color.
 */
internal fun confidenceColorProvider(mapDelta: MapDelta?, tq: TqColors): ((Int, Int) -> Color?)? {
    if (mapDelta == null) return null
    return { rowIdx, colIdx ->
        when (mapDelta.cellConfidence(rowIdx, colIdx)) {
            MapDelta.Confidence.HIGH -> tq.lime.copy(alpha = 0.125f)
            MapDelta.Confidence.MEDIUM -> tq.blue.copy(alpha = 0.125f)
            MapDelta.Confidence.LOW -> tq.chart[8].copy(alpha = 0.125f)
            MapDelta.Confidence.NONE -> null
        }
    }
}

/**
 * Formats a coverage summary string for a [MapDelta].
 */
internal fun coverageSummary(mapDelta: MapDelta): String {
    val pct = "%.0f".format(java.util.Locale.ROOT, mapDelta.coverage * 100)
    val avg = "%.1f".format(java.util.Locale.ROOT, mapDelta.avgSamplesPerModifiedCell)
    return "Coverage: $pct% (${mapDelta.cellsWithData}/${mapDelta.totalCells} cells) | Avg samples: $avg/cell"
}

@Composable
internal fun ConfidenceLegend() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 8.dp)
    ) {
        LegendItem(color = TqTheme.colors.lime.copy(alpha = 0.125f).compositeOver(Color.Black), label = "High (>20)")
        LegendItem(color = TqTheme.colors.blue.copy(alpha = 0.125f).compositeOver(Color.Black), label = "Medium (5–20)")
        LegendItem(color = TqTheme.colors.chart[8].copy(alpha = 0.125f).compositeOver(Color.Black), label = "Low (1–4)")
        LegendItem(color = TqTheme.colors.ink.copy(alpha = 0.18f).compositeOver(TqTheme.colors.plate2), label = "Interpolated (0)")
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .background(color, RoundedCornerShape(2.dp))
        )
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun PerRpmTable(
    analysis: List<RpmBreakpointAnalysis>?,
    col1: String, col2: String, col3: String, col4: String?, unit: String
) {
    if (analysis.isNullOrEmpty()) {
        Text("No per-RPM data available.", style = MaterialTheme.typography.bodySmall)
        return
    }

    Card(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Per-RPM Breakpoint Analysis", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            // Header row
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(col1, fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                Text("Samples", fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                Text(col2, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text(col3, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (col4 != null) {
                    Text(col4, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                Text("Conf.", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()

            for (row in analysis) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(row.rpm.toInt().toString(), modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                    Text(row.sampleCount.toString(), modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                    Text(String.format(java.util.Locale.ROOT, "%.1f", row.avgError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text(String.format(java.util.Locale.ROOT, "%.1f", row.maxError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (col4 != null) {
                        Text(String.format(java.util.Locale.ROOT, "%.2f", row.correction), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    }
                    Box(modifier = Modifier.width(50.dp), contentAlignment = Alignment.CenterStart) {
                        ConfidenceDot(row.confidence)
                    }
                }
            }
        }
    }
}

// ── Chain Health Bar ──────────────────────────────────────────────────

@Composable
internal fun ChainLinkBar(label: String, okPercent: Double) {
    val clamped = okPercent.coerceIn(0.0, 100.0)
    val barColor = when {
        clamped >= 90 -> ChartGreen
        clamped >= 70 -> ChartOrange
        else -> ChartRed
    }
    val needsFix = clamped < 80

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(260.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(16.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(4.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction = (clamped / 100.0).toFloat())
                    .background(barColor, shape = RoundedCornerShape(4.dp))
            )
        }
        Text(
            "${String.format(java.util.Locale.ROOT, "%.0f", clamped)}% OK${if (needsFix) " ← FIX" else ""}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(90.dp).padding(start = 8.dp),
            fontWeight = if (needsFix) FontWeight.Bold else FontWeight.Normal
        )
    }
}

