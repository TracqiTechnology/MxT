package ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import androidx.compose.foundation.background
import ui.theme.TqColors
import ui.theme.TqTheme
import ui.theme.TqFonts

data class ChartSeries(
    val name: String,
    val points: List<Pair<Double, Double>>,
    val color: Color,
    val showLine: Boolean = true,
    val showPoints: Boolean = false,
    val strokeWidth: Float = 2f,
    /** Draw the line dashed (a reference the actual series is measured against). */
    val dashed: Boolean = false,
    /**
     * A point without a value (NaN) is a gap: the line stops before it and starts again after it, and the x axis
     * still covers it. Otherwise the line joins the points on both sides, as sparse log channels need.
     */
    val showGaps: Boolean = false
)

/** The series a [LineChart] draws, published as semantics so the plotted points can be read. */
val ChartSeriesKey = SemanticsPropertyKey<List<ChartSeries>>("ChartSeries")
private var SemanticsPropertyReceiver.chartSeries by ChartSeriesKey

@Composable
fun LineChart(
    series: List<ChartSeries>,
    title: String = "",
    xAxisLabel: String = "",
    yAxisLabel: String = "",
    modifier: Modifier = Modifier.fillMaxSize()
) {
    if (series.isEmpty() || series.all { it.points.isEmpty() }) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text("No data", color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f))
        }
        return
    }

    val allPoints = series.flatMap { it.points }.filter { it.first.isFinite() && it.second.isFinite() }

    if (allPoints.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text("No data", color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f))
        }
        return
    }

    val gapXs = series.filter { it.showGaps }.flatMap { it.points }.map { it.first }.filter { it.isFinite() }
    val bounds = remember(allPoints, gapXs) {
        val xs = allPoints.map { it.first } + gapXs
        val xMin = xs.min()
        val xMax = xs.max()
        val yMin = allPoints.minOf { it.second }
        val yMax = allPoints.maxOf { it.second }
        val xPad = if (xMax - xMin == 0.0) 1.0 else (xMax - xMin) * 0.05
        val yPad = if (yMax - yMin == 0.0) 1.0 else (yMax - yMin) * 0.05
        ChartBounds(xMin - xPad, xMax + xPad, yMin - yPad, yMax + yPad)
    }

    val density = LocalDensity.current
    val leftMarginDp = 54.dp
    val rightMarginDp = 16.dp
    val leftMarginPx = with(density) { leftMarginDp.toPx() }
    val bottomMarginPx = with(density) { 22.dp.toPx() }
    val rightMarginPx = with(density) { rightMarginDp.toPx() }
    val topMarginPx = with(density) { 8.dp.toPx() }
    val textMeasurer = rememberTextMeasurer()

    Column(modifier = modifier.semantics { chartSeries = series }) {
        if (title.isNotEmpty()) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(4.dp)
            )
        }

        // Legend: one entry for the series that share a name and a look (every pull of a log).
        val legend = remember(series) { series.distinctBy { it.copy(points = emptyList()) } }
        if (legend.size > 1) {
            Row(
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                legend.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Canvas(modifier = Modifier.width(18.dp).height(10.dp)) {
                            val cy = size.height / 2f
                            if (s.showLine) {
                                val dash = if (s.dashed) PathEffect.dashPathEffect(floatArrayOf(6f, 4f)) else null
                                drawLine(
                                    color = s.color,
                                    start = Offset(0f, cy),
                                    end = Offset(size.width, cy),
                                    strokeWidth = s.strokeWidth.coerceIn(2f, 3.2f),
                                    pathEffect = dash
                                )
                            } else {
                                drawCircle(s.color, radius = 4f, center = Offset(size.width / 2f, cy))
                            }
                        }
                        Spacer(Modifier.width(5.dp))
                        Text(s.name, fontSize = 11.sp, color = MaterialTheme.colorScheme.onBackground)
                    }
                }
            }
        }

        val tq = TqTheme.colors
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth().background(tq.plate2),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Dedicated left strip for rotated Y-axis label so it can never overlap tick numbers
            if (yAxisLabel.isNotEmpty()) {
                Box(
                    modifier = Modifier.padding(start = 4.dp, end = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = yAxisLabel,
                        fontSize = 10.sp,
                        maxLines = 1,
                        softWrap = false,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier
                            .layout { measurable, constraints ->
                                val placeable = measurable.measure(
                                    constraints.copy(minWidth = 0, maxWidth = constraints.maxHeight, minHeight = 0)
                                )
                                layout(placeable.height, placeable.width) {
                                    placeable.place(
                                        x = -(placeable.width - placeable.height) / 2,
                                        y = (placeable.width - placeable.height) / 2
                                    )
                                }
                            }
                            .graphicsLayer { rotationZ = -90f }
                    )
                }
            }

            Canvas(modifier = Modifier.weight(1f).fillMaxHeight()) {
                drawChartArea(bounds, series, leftMarginPx, topMarginPx, rightMarginPx, bottomMarginPx, textMeasurer, tq)
            }
        }

        // Dedicated bottom strip for X-axis label so it can never overlap tick numbers
        if (xAxisLabel.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tq.plate2)
                    .padding(
                        start = leftMarginDp + if (yAxisLabel.isNotEmpty()) 18.dp else 0.dp,
                        end = rightMarginDp,
                        top = 1.dp,
                        bottom = 3.dp
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = xAxisLabel,
                    fontSize = 10.sp,
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
        }
    }
}

private data class ChartBounds(val xMin: Double, val xMax: Double, val yMin: Double, val yMax: Double)

private fun DrawScope.drawChartArea(
    bounds: ChartBounds,
    seriesList: List<ChartSeries>,
    leftMargin: Float,
    topMargin: Float,
    rightMargin: Float,
    bottomMargin: Float,
    textMeasurer: TextMeasurer,
    tq: TqColors,
) {
    val chartW = size.width - leftMargin - rightMargin
    val chartH = size.height - topMargin - bottomMargin
    if (chartW <= 0f || chartH <= 0f) return
    val xRange = bounds.xMax - bounds.xMin
    val yRange = bounds.yMax - bounds.yMin
    if (!xRange.isFinite() || !yRange.isFinite() || xRange <= 0.0 || yRange <= 0.0) return
    val formatter = DecimalFormat("#.##", DecimalFormatSymbols(Locale.ROOT))
    val tickLabelStyle = TextStyle(color = tq.chartAxis, fontFamily = TqFonts.Mono, fontSize = 10.sp)

    fun mapX(x: Double) = (leftMargin + (x - bounds.xMin) / xRange * chartW).toFloat()
    fun mapY(y: Double) = (topMargin + chartH - (y - bounds.yMin) / yRange * chartH).toFloat()

    // Grid lines
    val xTicks = niceTickValues(bounds.xMin, bounds.xMax, 8)
    val yTicks = niceTickValues(bounds.yMin, bounds.yMax, 6)

    for (tick in xTicks) {
        val x = mapX(tick)
        val clean = if (tick == 0.0) 0.0 else tick
        drawLine(tq.chartGrid, Offset(x, topMargin), Offset(x, topMargin + chartH), strokeWidth = 0.5f)
        drawLine(tq.chartGrid, Offset(x, topMargin + chartH), Offset(x, topMargin + chartH + 5f), strokeWidth = 1f)
        val tickText = textMeasurer.measure(formatter.format(clean), tickLabelStyle)
        drawText(tickText, topLeft = Offset(x - tickText.size.width / 2f, topMargin + chartH + 4f))
    }

    for (tick in yTicks) {
        val y = mapY(tick)
        val clean = if (tick == 0.0) 0.0 else tick
        drawLine(tq.chartGrid, Offset(leftMargin, y), Offset(leftMargin + chartW, y), strokeWidth = 0.5f)
        drawLine(tq.chartGrid, Offset(leftMargin - 5f, y), Offset(leftMargin, y), strokeWidth = 1f)
        val tickText = textMeasurer.measure(formatter.format(clean), tickLabelStyle)
        drawText(tickText, topLeft = Offset(leftMargin - tickText.size.width - 6f, y - tickText.size.height / 2f))
    }

    // Border
    drawRect(
        tq.chartGrid,
        topLeft = Offset(leftMargin, topMargin),
        size = androidx.compose.ui.geometry.Size(chartW, chartH),
        style = Stroke(1f)
    )

    // Series: draw solid lines first and dashed reference/base lines on top so overlapping
    // Base vs Candidate traces remain clearly distinguishable instead of hidden under a solid line.
    val drawOrder = seriesList.filterNot { it.dashed } + seriesList.filter { it.dashed }
    for (series in drawOrder) {
        val inOrder = series.points.filter { it.first.isFinite() }.sortedBy { it.first }
        val sorted = inOrder.filter { it.second.isFinite() }
        if (sorted.isEmpty()) continue

        if (series.showLine && sorted.size > 1) {
            val path = Path().apply {
                var joined = false
                for ((x, y) in if (series.showGaps) inOrder else sorted) {
                    when {
                        !y.isFinite() -> joined = false
                        joined -> lineTo(mapX(x), mapY(y))
                        else -> {
                            moveTo(mapX(x), mapY(y))
                            joined = true
                        }
                    }
                }
            }
            val dash = if (series.dashed) PathEffect.dashPathEffect(floatArrayOf(14f, 10f)) else null
            drawPath(path, series.color, style = Stroke(series.strokeWidth, pathEffect = dash))
        }

        if (series.showPoints) {
            for (point in sorted) {
                drawCircle(series.color, radius = 3f, center = Offset(mapX(point.first), mapY(point.second)))
            }
        }
    }
}

internal fun niceTickValues(min: Double, max: Double, targetCount: Int): List<Double> {
    if (!min.isFinite() || !max.isFinite() || targetCount <= 0) return emptyList()
    if (max <= min) return listOf(min)
    val range = max - min
    if (!range.isFinite() || range <= 0.0) {
        val half = max / 2.0 - min / 2.0
        if (!half.isFinite() || half <= 0.0) return listOf(min, max)
        val step = half / (targetCount / 2.0).coerceAtLeast(1.0)
        return (0..targetCount).mapNotNull { i ->
            val v = min + step * i
            if (v.isFinite() && v <= max) v else null
        }.distinct()
    }
    val roughStep = range / targetCount
    val magnitude = Math.pow(10.0, Math.floor(Math.log10(roughStep)))
    if (!magnitude.isFinite() || magnitude <= 0.0) return listOf(min, max)
    val residual = roughStep / magnitude

    val niceStep = when {
        residual <= 1.5 -> magnitude
        residual <= 3.0 -> 2.0 * magnitude
        residual <= 7.0 -> 5.0 * magnitude
        else -> 10.0 * magnitude
    }
    if (!niceStep.isFinite() || niceStep <= 0.0) return listOf(min, max)

    val maxTicks = (targetCount * 4).coerceIn(20, 100)
    val ticks = mutableListOf<Double>()
    var tick = Math.ceil(min / niceStep) * niceStep
    if (!tick.isFinite()) return listOf(min, max)
    var count = 0
    while (tick <= max && count < maxTicks) {
        ticks.add(tick)
        val next = tick + niceStep
        if (!next.isFinite() || next <= tick) break
        tick = next
        count++
    }
    return if (ticks.isEmpty()) listOf(min, max) else ticks
}
