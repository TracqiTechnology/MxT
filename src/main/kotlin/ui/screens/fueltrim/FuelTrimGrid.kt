package ui.screens.fueltrim

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import domain.model.fueltrim.CellReason
import domain.model.fueltrim.FuelTrimCellDiagnostic
import domain.model.fueltrim.FuelTrimCell
import domain.model.fueltrim.FuelTrimProposal
import ui.components.MapCellDashedKey
import ui.components.drawCellOutline
import ui.theme.TqColors
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/**
 * What the grid shows: the draft after the pass, what the draft holds now, the change the pass makes to the
 * logs' revision, or the log samples behind each cell.
 */
enum class FuelTrimView(val tag: String) { PROPOSED("draft"), CURRENT("parent"), CHANGE("change"), SAMPLES("samples") }

/** What the analysis made of a cell the log reached. */
enum class SampleCategory {
    CORRECTED, WITHIN, TOO_FEW;

    companion object {
        /** Null for a cell no sample counted for. */
        fun of(cell: FuelTrimCellDiagnostic): SampleCategory? = when {
            cell.sampleCount == 0 -> null
            cell.rejected -> TOO_FEW
            cell.correctionApplied != 0.0 -> CORRECTED
            else -> WITHIN
        }
    }
}

private val axisFormat = DecimalFormat("#.#", DecimalFormatSymbols(Locale.ROOT))
private val inspectorFormat = DecimalFormat("#,##0.##", DecimalFormatSymbols(Locale.ROOT))

/** A rk_w value as the grid shows it: three decimals. */
internal fun valueText(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

/** "−6.1" or "·" for an unchanged cell. */
internal fun changeText(changePercent: Double?): String =
    changePercent?.let { CellReason.signedOneDecimal(it) } ?: "·"

/** "3,200 rpm · 120 % load" for the inspector's title. */
internal fun cellTitle(rpm: Double, load: Double): String =
    "${inspectorFormat.format(rpm)} rpm · ${inspectorFormat.format(load)} % load"

/** The values and the change the grid works from, per cell, on the table's own axes. */
class FuelTrimGridData(
    val rpm: Array<Double>,
    val load: Array<Double>,
    /** The logs' revision's cells. */
    val parent: Array<Array<Double>>,
    /** The draft's cells after the pass (what "Write" puts there). */
    val proposed: Array<Array<Double>>,
    /** What the draft holds now. */
    val current: Array<Array<Double>> = parent,
    /** The analysis of each cell, once logs are read. */
    val samples: Array<Array<FuelTrimCellDiagnostic>>? = null,
    val storedRpmTop: Double? = null,
    val storedLoadTop: Double? = null,
    val kept: Set<FuelTrimCell> = emptySet(),
) {
    fun sampleCount(r: Int, c: Int): Int = samples?.getOrNull(r)?.getOrNull(c)?.sampleCount ?: 0
    fun category(r: Int, c: Int): SampleCategory? = samples?.getOrNull(r)?.getOrNull(c)?.let(SampleCategory::of)
    fun count(category: SampleCategory): Int =
        rpm.indices.sumOf { r -> load.indices.count { c -> category(r, c) == category } }

    fun change(r: Int, c: Int): Double? = FuelTrimProposal.changePercent(parent[r][c], proposed[r][c])
    fun changed(r: Int, c: Int): Boolean = proposed[r][c] != parent[r][c]

    fun uncorrectedExtension(r: Int, c: Int): Boolean {
        val beyond = storedRpmTop?.let { rpm[r] > it } == true || storedLoadTop?.let { load[c] > it } == true
        return beyond && (category(r, c) != SampleCategory.CORRECTED || (r to c) in kept)
    }

    private val values: Map<FuelTrimView, List<Double>> = mapOf(
        FuelTrimView.CURRENT to current.flatMap { it.toList() },
        FuelTrimView.PROPOSED to proposed.flatMap { it.toList() },
        FuelTrimView.CHANGE to parent.indices.flatMap { r -> parent[r].indices.map { c -> change(r, c) ?: 0.0 } },
    )

    fun min(view: FuelTrimView): Double = values[view]?.minOrNull() ?: 0.0
    fun max(view: FuelTrimView): Double = values[view]?.maxOrNull() ?: 0.0
    fun maxAbsChange(): Double = values.getValue(FuelTrimView.CHANGE).maxOfOrNull { abs(it) } ?: 0.0
}

/** The fill of a cell: violet ramp on the values, blue/amber heat on the change. */
internal fun cellFill(data: FuelTrimGridData, view: FuelTrimView, r: Int, c: Int, colors: TqColors): Color =
    when (view) {
        FuelTrimView.CHANGE -> {
            val change = data.change(r, c)
            val top = data.maxAbsChange()
            if (change == null || top == 0.0) Color.Transparent
            else (if (change < 0) colors.blue else colors.amber)
                .copy(alpha = (0.14 + abs(change) / top * 0.36).toFloat())
        }
        FuelTrimView.SAMPLES -> when (data.category(r, c)) {
            SampleCategory.CORRECTED -> colors.violet.copy(alpha = 0.6f)
            SampleCategory.WITHIN -> colors.violetFill
            SampleCategory.TOO_FEW, null -> Color.Transparent
        }
        else -> {
            val value = if (view == FuelTrimView.CURRENT) data.current[r][c] else data.proposed[r][c]
            val lo = data.min(view)
            val hi = data.max(view)
            val normalised = if (hi > lo) (value - lo) / (hi - lo) else 0.0
            colors.violet.copy(alpha = (0.05 + normalised * 0.5).toFloat())
        }
    }

@Composable
fun FuelTrimGrid(
    data: FuelTrimGridData,
    view: FuelTrimView,
    selected: Pair<Int, Int>?,
    onSelect: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val textStyle = TqTheme.typography.monoNumbers.copy(fontSize = 11.5.sp, textAlign = TextAlign.Center)
    val headerStyle = TqTheme.typography.monoNumbers.copy(fontSize = 11.sp, textAlign = TextAlign.Center)
    // The cell fits the widest label of any view (and the load header) at the current font scale, with 6 dp
    // either side, so labels never touch; 54 x 30 dp is the floor at the default scale.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val cellSize = remember(data, textStyle, headerStyle, density) {
        val labels = buildList {
            // Reserve worst-case value/change widths so cell width and horizontal-scroll
            // layout never shift when a log analysis clears or finishes during reload.
            add("0.0000")
            add("-25.0%")
            add("+25.0%")
            for (r in data.rpm.indices) for (c in data.load.indices) {
                add(valueText(data.current[r][c]))
                add(valueText(data.proposed[r][c]))
                add(changeText(data.change(r, c)))
            }
        }.distinct()
        val shown = labels.map { measurer.measure(it, textStyle, maxLines = 1).size }
        val headers = data.load.map { measurer.measure(axisFormat.format(it), headerStyle, maxLines = 1).size }
        val widest = (shown + headers).maxOfOrNull { it.width } ?: 0
        val tallest = shown.maxOfOrNull { it.height } ?: 0
        with(density) { maxOf(54.dp, widest.toDp() + 12.dp) to maxOf(30.dp, tallest.toDp() + 8.dp) }
    }
    val cellWidth = cellSize.first
    val cellHeight = cellSize.second
    // The rpm column: 8 dp spacer, 6 dp end padding, and the widest rpm label between.
    val headerWidth = remember(data, headerStyle, density) {
        val widest = data.rpm.maxOfOrNull { measurer.measure(axisFormat.format(it), headerStyle, maxLines = 1).size.width } ?: 0
        with(density) { maxOf(60.dp, widest.toDp() + 14.dp) }
    }
    val selectedRing = if (colors.isDark) Color.White else colors.text

    val horizontalScrollState = rememberScrollState()
    BoxWithConstraints(modifier = modifier.testTag("fuel-trim-grid")) {
        // The grid scrolls sideways only when the screen is narrower than its 16 columns need: a scroll
        // container that is not needed would also stop the page's own scroll from reaching a cell.
        val needsScroll = maxWidth < cellWidth * data.load.size + headerWidth + 2.dp * data.load.size
        Column {
        Text(
            "load (rl_w %) →",
            style = TqTheme.typography.labelMedium,
            color = colors.text3,
            modifier = Modifier.padding(start = headerWidth, bottom = 4.dp).testTag("fuel-trim-grid-caption"),
        )
        val sideways = if (needsScroll) Modifier.horizontalScroll(horizontalScrollState) else Modifier
        Column(modifier = sideways, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Spacer(Modifier.width(headerWidth))
                data.load.forEachIndexed { c, load ->
                    Text(
                        axisFormat.format(load),
                        style = headerStyle,
                        color = colors.text3,
                        modifier = Modifier.width(cellWidth).testTag("fuel-trim-grid-load-$c"),
                    )
                }
            }
            data.rpm.forEachIndexed { r, rpm ->
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        axisFormat.format(rpm),
                        style = headerStyle.copy(textAlign = TextAlign.End),
                        color = colors.text3,
                        modifier = Modifier.width(headerWidth - 8.dp).padding(end = 6.dp).testTag("fuel-trim-grid-rpm-$r"),
                    )
                    Spacer(Modifier.width(8.dp))
                    data.load.indices.forEach { c ->
                        val isSelected = selected == (r to c)
                        val isDashed = (view == FuelTrimView.PROPOSED || view == FuelTrimView.CHANGE) &&
                            data.uncorrectedExtension(r, c)
                        val ring = when {
                            isSelected -> Modifier.border(2.dp, selectedRing)
                            isDashed -> Modifier
                            view == FuelTrimView.PROPOSED && data.changed(r, c) -> Modifier.border(1.5.dp, colors.amber)
                            view == FuelTrimView.SAMPLES && data.category(r, c) != SampleCategory.CORRECTED &&
                                data.category(r, c) != SampleCategory.WITHIN -> Modifier.border(
                                1.dp, if (data.category(r, c) == null) colors.line else colors.controlEdgeHover
                            )
                            else -> Modifier
                        }
                        val text = when (view) {
                            FuelTrimView.CURRENT -> valueText(data.current[r][c])
                            FuelTrimView.PROPOSED -> valueText(data.proposed[r][c])
                            FuelTrimView.CHANGE -> changeText(data.change(r, c))
                            FuelTrimView.SAMPLES -> data.sampleCount(r, c).let { if (it == 0) "" else it.toString() }
                        }
                        Box(
                            modifier = Modifier
                                .width(cellWidth)
                                .height(cellHeight)
                                .background(cellFill(data, view, r, c, colors))
                                .then(ring)
                                .drawBehind {
                                    if (isDashed) drawCellOutline(colors.cellChanged, if (isSelected) 2.dp else 1.dp, dashed = true)
                                }
                                .clickable(role = Role.Button) { onSelect(r, c) }
                                .semantics { if (isDashed) set(MapCellDashedKey, true) }
                                .testTag("fuel-trim-grid-cell-$r-$c"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(text, style = textStyle, color = colors.text, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
    }
}

/** The colour ramp of [view] with its min and max at the right. */
@Composable
fun FuelTrimLegend(data: FuelTrimGridData, view: FuelTrimView, modifier: Modifier = Modifier) {
    val colors = TqTheme.colors
    val ramp = when (view) {
        FuelTrimView.CHANGE -> Brush.horizontalGradient(
            listOf(colors.blue.copy(alpha = 0.5f), colors.blue.copy(alpha = 0.14f), Color.Transparent, colors.amber.copy(alpha = 0.14f), colors.amber.copy(alpha = 0.5f))
        )
        else -> Brush.horizontalGradient(listOf(colors.violet.copy(alpha = 0.05f), colors.violet.copy(alpha = 0.55f)))
    }
    val lo = data.min(view)
    val hi = data.max(view)
    val minText = if (view == FuelTrimView.CHANGE) CellReason.signedOneDecimal(lo) + " %" else valueText(lo)
    val maxText = if (view == FuelTrimView.CHANGE) CellReason.signedOneDecimal(hi) + " %" else valueText(hi)
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(minText, style = TqTheme.typography.monoNumbers.copy(fontSize = 11.sp), color = colors.text3, modifier = Modifier.testTag("fuel-trim-legend-min"))
        Box(Modifier.width(120.dp).height(8.dp).background(ramp).border(1.dp, colors.line))
        Text(maxText, style = TqTheme.typography.monoNumbers.copy(fontSize = 11.sp), color = colors.text3, modifier = Modifier.testTag("fuel-trim-legend-max"))
    }
}

/** What the inspector shows about one cell. */
class CellInspection(
    val rpm: Double,
    val load: Double,
    val parentValue: Double,
    val newValue: Double,
    /** The value the draft holds now (as the app re-read it from the BIN). */
    val inDraftNow: Double?,
    val changePercent: Double?,
    val reason: CellReason?,
    val additiveAdaptationSuspect: Boolean,
    val outlierDownweighted: Int,
    val kept: Boolean,
    val avgPfiSharePercent: Double? = null,
)

/** The inspector's body for [cell]; the plate around it is the screen's. */
@Composable
fun FuelTrimInspectorBody(
    cell: CellInspection?,
    parentLabel: String,
    draftLabel: String?,
    onKeep: () -> Unit,
    onUndoKeep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (cell == null) {
            Text(
                "Select a cell to see why it changes.",
                style = type.bodyMedium, color = colors.text2,
                modifier = Modifier.testTag("fuel-trim-inspector-empty"),
            )
            return@Column
        }
        Text(cellTitle(cell.rpm, cell.load), style = type.titleMedium, color = colors.text, modifier = Modifier.testTag("fuel-trim-inspector-title"))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                valueText(cell.parentValue),
                style = type.titleLarge.copy(fontSize = 22.sp), color = colors.text2,
                modifier = Modifier.testTag("fuel-trim-inspector-old"),
            )
            Text("→", style = type.titleLarge.copy(fontSize = 22.sp), color = colors.text3)
            Text(
                valueText(cell.newValue),
                style = type.titleLarge.copy(fontSize = 28.sp), color = colors.violet,
                modifier = Modifier.testTag("fuel-trim-inspector-new"),
            )
        }
        Text(
            cell.changePercent?.let { CellReason.signedOneDecimal(it) + " %" } ?: "No change",
            style = type.bodyMedium, color = colors.text,
            modifier = Modifier.testTag("fuel-trim-inspector-change"),
        )
        if (cell.inDraftNow != null && draftLabel != null) {
            Text(
                "In $draftLabel now: ${valueText(cell.inDraftNow)}",
                style = type.bodySmall, color = colors.text3,
                modifier = Modifier.testTag("fuel-trim-inspector-in-draft"),
            )
        }
        Text(
            cell.reason?.text ?: "Load logs to see why a cell changes.",
            style = type.bodyMedium, color = colors.text2,
            modifier = Modifier.fillMaxWidth().testTag("fuel-trim-inspector-reason"),
        )
        if (cell.additiveAdaptationSuspect) {
            Text(
                "⚠ additive adaptation not logged — idle correction suspect",
                style = type.bodySmall, color = colors.coral,
                modifier = Modifier.testTag("fuel-trim-inspector-ora"),
            )
        }
        if (cell.outlierDownweighted > 0) {
            Text(
                "Outliers down-weighted: ${cell.outlierDownweighted}",
                style = type.bodySmall, color = colors.text3,
                modifier = Modifier.testTag("fuel-trim-inspector-outliers"),
            )
        }
        cell.avgPfiSharePercent?.let { pfiPct ->
            val gdiPct = (100.0 - pfiPct).coerceIn(0.0, 100.0)
            Text(
                String.format(Locale.ROOT, "Fuel split in cell: %.0f%% PFI / %.0f%% GDI", pfiPct, gdiPct),
                style = type.bodySmall, color = colors.text3,
                modifier = Modifier.testTag("fuel-trim-inspector-pfi-split"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ui.components.tq.TqOutlineButton(
                text = "Keep $parentLabel",
                onClick = onKeep,
                enabled = cell.newValue != cell.parentValue,
                small = true,
                modifier = Modifier.testTag("fuel-trim-keep"),
            )
            if (cell.kept) {
                ui.components.tq.TqOutlineButton(
                    text = "Undo keep",
                    onClick = onUndoKeep,
                    small = true,
                    modifier = Modifier.testTag("fuel-trim-unkeep"),
                )
            }
        }
    }
}
