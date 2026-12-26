package ui.screens.logger

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logger.ConnectionType
import data.logger.LogSample
import data.logger.LogVariable
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanChannel
import data.logger.uds.PcanChannelInfo
import data.logger.uds.PcanChannelState
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.StandardUdsDids
import data.logger.uds.UdsProbeResult
import data.model.EcuPlatform
import data.parser.ecu.EcuFile
import di.rememberLoggerViewModel
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import domain.port.RecordingSaveStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.niceTickValues
import ui.components.tq.Plate
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.theme.TqTheme
import java.io.File
import java.text.DecimalFormat

@Composable
internal fun LiveDataTab(
    variables: List<LogVariable>,
    latestSample: LogSample?
) {
    if (variables.isEmpty() && latestSample == null) {
        EmptyTab("No data yet")
        return
    }

    Plate(Modifier.fillMaxSize().padding(16.dp), contentPadding = PaddingValues(12.dp)) {
        Row {
            TqTableHeaderCell("Signal", Modifier.weight(1.5f))
            TqTableHeaderCell("Alias", Modifier.weight(1.5f))
            TqTableHeaderCell("Value", Modifier.weight(1f), numeric = true)
            TqTableHeaderCell("Unit", Modifier.weight(0.8f))
        }
        TqTableRowDivider()
        Box(modifier = Modifier.weight(1f)) {
            val listState = rememberLazyListState()

            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(variables) { variable ->
                    val value = latestSample?.values?.getOrNull(variable.index)

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TqTableCell(variable.name, Modifier.weight(1.5f))
                        TqTableCell(variable.alias, Modifier.weight(1.5f))
                        TqTableCell(value?.let { formatLiveValue(it) } ?: "—", Modifier.weight(1f), numeric = true)
                        TqTableCell(variable.unit, Modifier.weight(0.8f))
                    }
                    TqTableRowDivider()
                }
            }

            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            )
        }
    }
}

/** A tab with nothing to show says what is missing. */
@Composable
private fun EmptyTab(text: String) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        Text(text, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text2)
    }
}

@Composable
internal fun ChartTab(
    variables: List<LogVariable>,
    recentSamples: List<LogSample>
) {
    if (recentSamples.isEmpty()) {
        EmptyTab("No data to chart yet")
        return
    }

    val chartColors = listOf(
        TqTheme.colors.chart[0],  // Amber
        TqTheme.colors.chart[2],  // Blue
        TqTheme.colors.chart[1],  // Green
        TqTheme.colors.chart[4],  // Red
        TqTheme.colors.chart[5],  // Purple
        TqTheme.colors.chart[7],  // Cyan
        TqTheme.colors.chart[6],  // Deep Orange
        TqTheme.colors.chart[9],  // Blue Grey
    )

    var combinedView by remember { mutableStateOf(true) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            TqSegmented(
                options = listOf(true, false),
                selected = combinedView,
                onSelect = { combinedView = it },
                label = { if (it) "Combined" else "Individual" },
            )
        }

        TqTableRowDivider()

        if (combinedView) {
            CombinedChart(variables, recentSamples, chartColors)
        } else {
            IndividualCharts(variables, recentSamples, chartColors)
        }
    }
}

@Composable
private fun IndividualCharts(
    variables: List<LogVariable>,
    recentSamples: List<LogSample>,
    chartColors: List<Color>
) {
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp)
    ) {
        for ((idx, variable) in variables.withIndex()) {
            val color = chartColors[idx % chartColors.size]
            val timestamps = recentSamples.map { it.timestamp }
            val values = recentSamples.mapNotNull { it.values.getOrNull(variable.index) }

            if (values.isEmpty() || timestamps.size != values.size) continue

            val points = timestamps.zip(values).map { (t, v) -> t to v }
            val series = listOf(
                ChartSeries(
                    name = variable.alias.ifEmpty { variable.name },
                    points = points,
                    color = color,
                    strokeWidth = 1.5f
                )
            )

            LineChart(
                series = series,
                title = "${variable.alias.ifEmpty { variable.name }} (${variable.unit})",
                xAxisLabel = "Time (s)",
                yAxisLabel = variable.unit,
                modifier = Modifier.fillMaxWidth().height(220.dp)
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CombinedChart(
    variables: List<LogVariable>,
    recentSamples: List<LogSample>,
    chartColors: List<Color>
) {
    val tq = TqTheme.colors
    if (variables.isEmpty()) return

    // Group variables by unit for dual-axis assignment
    val unitGroups = variables.groupBy { it.unit.lowercase().trim() }
    val sortedUnits = unitGroups.entries.sortedByDescending { it.value.size }
    val leftUnit = sortedUnits.firstOrNull()?.key ?: ""
    val rightUnit = if (sortedUnits.size > 1) sortedUnits[1].key else null

    // Assign each variable to left or right axis
    data class AxisVar(val variable: LogVariable, val color: Color, val isLeft: Boolean)
    val axisVars = variables.mapIndexed { idx, v ->
        val unit = v.unit.lowercase().trim()
        AxisVar(v, chartColors[idx % chartColors.size], isLeft = unit == leftUnit || rightUnit == null)
    }

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()

    Column(modifier = Modifier.fillMaxSize().padding(8.dp)) {
        // Legend
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            for (av in axisVars) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Canvas(modifier = Modifier.size(10.dp)) {
                        drawCircle(av.color, radius = 5f)
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "${av.variable.alias.ifEmpty { av.variable.name }} (${av.variable.unit})" +
                                if (!av.isLeft && rightUnit != null) " ▸" else "",
                        style = TqTheme.typography.labelSmall,
                        color = av.color,
                        maxLines = 1
                    )
                }
            }
        }

        // Axis labels
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "◀ ${unitGroups[leftUnit]?.firstOrNull()?.unit ?: leftUnit}",
                style = TqTheme.typography.labelSmall,
                color = TqTheme.colors.text2
            )
            if (rightUnit != null) {
                Text(
                    "${unitGroups[rightUnit]?.firstOrNull()?.unit ?: rightUnit} ▶",
                    style = TqTheme.typography.labelSmall,
                    color = TqTheme.colors.text2
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Precompute per-variable data and ranges
        data class VarData(val av: AxisVar, val values: List<Double>, val min: Double, val max: Double)
        val timestamps = recentSamples.map { it.timestamp }
        val varDataList = axisVars.mapNotNull { av ->
            val vals = recentSamples.map { it.values.getOrElse(av.variable.index) { 0.0 } }
            if (vals.isEmpty()) null
            else {
                val mn = vals.min()
                val mx = vals.max()
                VarData(av, vals, mn, mx)
            }
        }

        // Compute axis ranges (union of all signals on each axis)
        val leftVars = varDataList.filter { it.av.isLeft }
        val rightVars = varDataList.filter { !it.av.isLeft }
        val leftMin = leftVars.minOfOrNull { it.min } ?: 0.0
        val leftMax = leftVars.maxOfOrNull { it.max } ?: 1.0
        val rightMin = rightVars.minOfOrNull { it.min } ?: 0.0
        val rightMax = rightVars.maxOfOrNull { it.max } ?: 1.0

        val leftMarginPx = with(density) { 64.dp.toPx() }
        val rightMarginPx = with(density) { if (rightUnit != null) 64.dp.toPx() else 16.dp.toPx() }
        val bottomMarginPx = with(density) { 32.dp.toPx() }
        val topMarginPx = with(density) { 8.dp.toPx() }

        Canvas(modifier = Modifier.fillMaxSize().weight(1f)) {
            val chartW = size.width - leftMarginPx - rightMarginPx
            val chartH = size.height - topMarginPx - bottomMarginPx
            if (chartW <= 0 || chartH <= 0) return@Canvas

            val formatter = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT))
            val tickLabelStyle = TextStyle(color = tq.chartAxis, fontSize = 10.sp)

            // Time axis
            val tMin = timestamps.firstOrNull() ?: 0.0
            val tMax = timestamps.lastOrNull() ?: 1.0
            val tRange = if (tMax > tMin) tMax - tMin else 1.0

            fun mapX(t: Double) = (leftMarginPx + (t - tMin) / tRange * chartW).toFloat()

            // Left Y axis mapping
            val lRange = if (leftMax > leftMin) leftMax - leftMin else 1.0
            val lPad = lRange * 0.05
            val lMin = leftMin - lPad
            val lMax = leftMax + lPad
            val lRangeP = lMax - lMin
            fun mapYLeft(y: Double) = (topMarginPx + chartH - (y - lMin) / lRangeP * chartH).toFloat()

            // Right Y axis mapping
            val rRange = if (rightMax > rightMin) rightMax - rightMin else 1.0
            val rPad = rRange * 0.05
            val rMin = rightMin - rPad
            val rMax = rightMax + rPad
            val rRangeP = rMax - rMin
            fun mapYRight(y: Double) = (topMarginPx + chartH - (y - rMin) / rRangeP * chartH).toFloat()

            // Draw grid and border
            drawRect(
                tq.chartGrid,
                topLeft = Offset(leftMarginPx, topMarginPx),
                size = androidx.compose.ui.geometry.Size(chartW, chartH),
                style = Stroke(1f)
            )

            // X axis ticks
            val xTicks = niceTickValues(tMin, tMax, 8)
            for (tick in xTicks) {
                val x = mapX(tick)
                drawLine(tq.chartGrid, Offset(x, topMarginPx), Offset(x, topMarginPx + chartH), strokeWidth = 0.5f)
                val label = textMeasurer.measure(formatter.format(tick), tickLabelStyle)
                drawText(label, topLeft = Offset(x - label.size.width / 2f, topMarginPx + chartH + 4f))
            }

            // Left Y axis ticks
            val leftTicks = niceTickValues(lMin, lMax, 6)
            for (tick in leftTicks) {
                val y = mapYLeft(tick)
                drawLine(tq.chartGrid, Offset(leftMarginPx, y), Offset(leftMarginPx + chartW, y), strokeWidth = 0.5f)
                val label = textMeasurer.measure(formatter.format(tick), tickLabelStyle)
                drawText(label, topLeft = Offset(leftMarginPx - label.size.width - 4f, y - label.size.height / 2f))
            }

            // Right Y axis ticks
            if (rightUnit != null) {
                val rightTicks = niceTickValues(rMin, rMax, 6)
                for (tick in rightTicks) {
                    val y = mapYRight(tick)
                    val label = textMeasurer.measure(formatter.format(tick), tickLabelStyle)
                    drawText(label, topLeft = Offset(leftMarginPx + chartW + 6f, y - label.size.height / 2f))
                }
            }

            // X axis label
            val xLabel = textMeasurer.measure("Time (s)", tickLabelStyle)
            drawText(xLabel, topLeft = Offset(
                leftMarginPx + chartW / 2f - xLabel.size.width / 2f,
                topMarginPx + chartH + 16f
            ))

            // Draw signals
            for (vd in varDataList) {
                if (vd.values.size < 2 || timestamps.size < 2) continue
                val path = Path()
                val mapY: (Double) -> Float = if (vd.av.isLeft) ::mapYLeft else ::mapYRight

                for (i in vd.values.indices) {
                    if (i >= timestamps.size) break
                    val x = mapX(timestamps[i])
                    val y = mapY(vd.values[i])
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }

                drawPath(path, vd.av.color, style = Stroke(width = 1.5f))
            }
        }

        // Time axis label at bottom
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.Center
        ) {
            Text(
                "Time: ${formatLiveValue(timestamps.firstOrNull() ?: 0.0)}s — ${formatLiveValue(timestamps.lastOrNull() ?: 0.0)}s  (${recentSamples.size} samples)",
                style = TqTheme.typography.labelSmall,
                color = TqTheme.colors.text2
            )
        }
    }
}

private fun formatLiveValue(value: Double): String {
    if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e9) {
        return value.toLong().toString()
    }
    return String.format(java.util.Locale.ROOT, "%.2f", value)
}
