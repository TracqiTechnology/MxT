package ui.screens.me7maps

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberMe7ProtectionViewModel
import domain.model.me7.MapSensorScalingResult
import domain.model.me7.MapSensorWizard
import domain.model.me7.MapSensorWizard.MapSensorPill
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.LabelledCheckbox
import ui.components.PageWithWriteBand
import ui.components.parseDecimalOrNull
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.WriteStatusLine
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.theme.TqTheme
import java.util.Locale

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * ME7 MAP Sensor linearization calculator (`Air Model -> MAP Sensor`).
 *
 * Composed from the TracQi design system (`Plate`, `TqSegmented`, `TqPillField`, `PageWithWriteBand`,
 * `WriteBand`) with a live 0–5 V / 0–6,000 hPa transfer chart comparing the open revision's curve
 * against the proposed sensor and the ECU's 5,120 hPa limit. Writes `DSLGRAD` and `DSLOFS` atomically.
 */
@Composable
fun Me7ProtectionScreen(
    viewModel: Me7ProtectionViewModel? = null
) {
    val vm = viewModel ?: rememberMe7ProtectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val nav = LocalNavigationState.current

    LaunchedEffect(state.mapSensorWriteOutcome) {
        if (state.mapSensorWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearMapSensorSuccessOutcome()
        }
    }

    val inRevLabel = (writeTarget as? WriteTarget.ToDraft)?.label ?: state.currentRevLabel ?: "file"
    val curGrad = state.dslgradPair?.let(MapSensorWizard::ecuDslgrad)
    val curOfs = state.dslofsPair?.let(MapSensorWizard::ecuDslofs)
    val calcResult = state.calcResult

    val bandValues = if (curGrad != null && curOfs != null && calcResult != null) {
        listOf(
            WriteBandValue(
                label = "DSLGRAD · In $inRevLabel",
                before = String.format(Locale.ROOT, "%.2f", curGrad),
                after = String.format(Locale.ROOT, "%.2f", calcResult.ecuDslgradHpaPerV),
                unit = "hPa/V",
            ),
            WriteBandValue(
                label = "DSLOFS · In $inRevLabel",
                before = String.format(Locale.ROOT, "%.2f", curOfs),
                after = String.format(Locale.ROOT, "%.2f", calcResult.ecuDslofsHpa),
                unit = "hPa",
            ),
        )
    } else emptyList()

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
        band = {
            WriteBand(
                title = "MAP Sensor",
                what = "DSLGRAD + DSLOFS",
                target = writeTarget,
                onWrite = { vm.requestMapSensorWrite(writeTarget) },
                enabled = state.mapSensorChanged,
                values = bandValues,
                reason = state.mapSensorRefusalReason,
                modifier = Modifier.testTag("map-sensor-write-band"),
                options = {
                    WriteStatusLine(state.mapSensorWriteOutcome.toWriteStatus(), Modifier.testTag("map-wizard-status"))
                },
            )
        },
    ) {
        val missingMap = when {
            !state.binLoaded -> null
            state.dslgradPair == null -> "DSLGRAD"
            state.dslofsPair == null -> "DSLOFS"
            else -> null
        }

        if (missingMap != null) {
            Plate(modifier = Modifier.fillMaxWidth().testTag("map-sensor-missing")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$missingMap is not in this definition",
                        style = TqTheme.typography.bodyMedium,
                        color = TqTheme.colors.text2,
                    )
                    TqOutlineButton(
                        text = "Open Setup",
                        onClick = { nav?.openCarSection(CarSection.Setup) },
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("map-sensor-open-setup"),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        Plate(modifier = Modifier.fillMaxWidth().testTag("map-wizard-result")) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val sideBySide = maxWidth >= 740.dp
                if (sideBySide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        MapSensorInputsColumn(
                            state = state,
                            vm = vm,
                            modifier = Modifier.width(340.dp),
                        )
                        MapSensorChartColumn(
                            state = state,
                            inRevLabel = inRevLabel,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        MapSensorInputsColumn(
                            state = state,
                            vm = vm,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        MapSensorChartColumn(
                            state = state,
                            inRevLabel = inRevLabel,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    state.pendingWrite?.let { pending ->
        Me7ProtectionWriteDialog(pending = pending, onConfirm = { vm.confirmWrite() }, onDismiss = { vm.dismissWrite() })
    }
}

@Composable
internal fun Me7ProtectionWriteDialog(
    pending: Me7ProtectionPendingWrite,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pending.title) },
        text = { Text(pending.message) },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("write-confirm-yes"),
                onClick = onConfirm,
            ) { Text("Yes") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("No") }
        },
    )
}

@Composable
private fun MapSensorInputsColumn(
    state: Me7ProtectionUiState,
    vm: Me7ProtectionViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val pillOptions: List<MapSensorPill?> = MapSensorPill.entries

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TqSegmented(
            options = pillOptions,
            selected = state.selectedPill,
            onSelect = { it?.let(vm::selectMapPill) },
            label = { it!!.label },
            optionTag = { "map-preset-${it!!.ordinal}" },
        )

        state.selectedPill?.let { pill ->
            Text(
                text = pill.partNumber,
                style = TqTheme.typography.monoNumbers,
                color = colors.text3,
                modifier = Modifier.testTag("map-sensor-part"),
            )
        }

        SensorPointRow(
            label = "V1",
            value = state.v1Text,
            unit = "V",
            tag = "map-wizard-v1",
            onValueChange = vm::updateV1,
        )
        SensorPointRow(
            label = "P1",
            value = state.p1Text,
            unit = "hPa abs",
            tag = "map-wizard-p1",
            onValueChange = vm::updateP1,
        )
        SensorPointRow(
            label = "V2",
            value = state.v2Text,
            unit = "V",
            tag = "map-wizard-v2",
            onValueChange = vm::updateV2,
        )
        SensorPointRow(
            label = "P2",
            value = state.p2Text,
            unit = "hPa abs",
            tag = "map-wizard-p2",
            onValueChange = vm::updateP2,
        )

        state.hardwareError?.let { Text(it, style = TqTheme.typography.bodySmall, color = colors.bad) }

        LabelledCheckbox(
            label = "5120-Hack Mode",
            checked = state.hack5120,
            onChange = vm::setHack5120,
            modifier = Modifier.testTag("map-wizard-5120"),
        )

        val warnings = state.calcResult?.warnings.orEmpty()
        if (warnings.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("map-wizard-warnings"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                warnings.forEach { warning ->
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatusDot(StatusKind.Warn, size = 8.dp, modifier = Modifier.padding(top = 5.dp))
                        Text(
                            text = warning,
                            style = TqTheme.typography.bodySmall,
                            color = colors.warn,
                        )
                    }
                }
            }
        }

        state.binHint?.takeIf { !state.hack5120 }?.let { hint ->
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.testTag("map-wizard-bin-hint"),
            ) {
                StatusDot(StatusKind.Warn, size = 8.dp, modifier = Modifier.padding(top = 5.dp))
                Text(
                    text = hint,
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
        }
    }
}

@Composable
private fun SensorPointRow(
    label: String,
    value: String,
    unit: String,
    tag: String,
    onValueChange: (String) -> Unit,
) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = TqTheme.typography.monoNumbers,
            color = colors.text2,
            modifier = Modifier.width(32.dp),
        )
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f).semantics { contentDescription = "$label, $unit" }.testTag(tag),
        )
        Text(
            text = unit,
            style = TqTheme.typography.monoNumbers,
            color = colors.text3,
            modifier = Modifier.width(64.dp),
        )
    }
}

@Composable
private fun MapSensorChartColumn(
    state: Me7ProtectionUiState,
    inRevLabel: String,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val binPhysical = if (state.dslgradPair != null && state.dslofsPair != null) {
        MapSensorWizard.physicalCurveFromBin(state.dslgradPair, state.dslofsPair, state.hack5120)
    } else null
    val proposedLabel = state.selectedPill?.let { "${it.label} sensor" } ?: "Proposed sensor"
    val v1 = state.v1Text.parseDecimalOrNull()
    val p1 = state.p1Text.parseDecimalOrNull()
    val v2 = state.v2Text.parseDecimalOrNull()
    val p2 = state.p2Text.parseDecimalOrNull()

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (binPhysical != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Canvas(modifier = Modifier.width(20.dp).height(8.dp)) {
                        drawLine(
                            color = colors.text2,
                            start = Offset(0f, size.height / 2f),
                            end = Offset(size.width, size.height / 2f),
                            strokeWidth = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                        )
                    }
                    Text(
                        text = "In $inRevLabel",
                        style = TqTheme.typography.bodySmall,
                        color = colors.text2,
                        modifier = Modifier.testTag("map-chart-legend-current"),
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Canvas(modifier = Modifier.width(20.dp).height(8.dp)) {
                    drawLine(
                        color = colors.violet,
                        start = Offset(0f, size.height / 2f),
                        end = Offset(size.width, size.height / 2f),
                        strokeWidth = 2.5.dp.toPx(),
                    )
                    drawCircle(
                        color = colors.violet,
                        radius = 3.5.dp.toPx(),
                        center = Offset(size.width / 2f, size.height / 2f),
                    )
                }
                Text(
                    text = proposedLabel,
                    style = TqTheme.typography.bodySmall,
                    color = colors.text,
                    modifier = Modifier.testTag("map-chart-legend-proposed"),
                )
            }
        }

        MapSensorTransferChart(
            binPhysical = binPhysical,
            calcResult = state.calcResult,
            p1Point = if (v1 != null && p1 != null) v1 to p1 else null,
            p2Point = if (v2 != null && p2 != null) v2 to p2 else null,
            showNativeLimit = !state.hack5120 && (state.calcResult?.pressureAt5VHpa ?: 0.0) > 2560.0,
            modifier = Modifier.fillMaxWidth().height(320.dp).testTag("map-sensor-chart"),
        )
    }
}

@Composable
private fun MapSensorTransferChart(
    binPhysical: Pair<Double, Double>?,
    calcResult: MapSensorScalingResult?,
    p1Point: Pair<Double, Double>?,
    p2Point: Pair<Double, Double>?,
    showNativeLimit: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val axisStyle = TqTheme.typography.monoNumbers.copy(color = colors.chartAxis)
    val limitStyle = TqTheme.typography.monoNumbers.copy(color = colors.text3)
    val warnStyle = TqTheme.typography.monoNumbers.copy(color = colors.warn)
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier) {
        val leftPad = 56.dp.toPx()
        val rightPad = 16.dp.toPx()
        val topPad = 14.dp.toPx()
        val bottomPad = 28.dp.toPx()
        val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
        val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

        val xMax = 5.0
        val yMax = 6000.0
        fun xPx(v: Double): Float = leftPad + (v.coerceIn(0.0, xMax) / xMax).toFloat() * plotW
        fun yPx(p: Double): Float = topPad + plotH - (p.coerceIn(0.0, yMax) / yMax).toFloat() * plotH

        // Horizontal grid & Y-axis ticks
        val yTicks = listOf(0, 1500, 3000, 4500, 6000)
        yTicks.forEach { tick ->
            val y = yPx(tick.toDouble())
            drawLine(
                color = colors.chartGrid,
                start = Offset(leftPad, y),
                end = Offset(leftPad + plotW, y),
                strokeWidth = 1.dp.toPx(),
            )
            val label = String.format(Locale.US, "%,d", tick)
            val measured = textMeasurer.measure(label, axisStyle)
            drawText(
                textLayoutResult = measured,
                topLeft = Offset(leftPad - measured.size.width - 8.dp.toPx(), y - measured.size.height / 2f),
            )
        }

        // X-axis ticks
        for (v in 0..5) {
            val x = xPx(v.toDouble())
            val measured = textMeasurer.measure(v.toString(), axisStyle)
            drawText(
                textLayoutResult = measured,
                topLeft = Offset(x - measured.size.width / 2f, topPad + plotH + 8.dp.toPx()),
            )
        }

        // Axis unit captions
        drawText(
            textLayoutResult = textMeasurer.measure("hPa abs", axisStyle),
            topLeft = Offset(leftPad + 6.dp.toPx(), topPad + 2.dp.toPx()),
        )
        val vUnit = textMeasurer.measure("V", axisStyle)
        drawText(
            textLayoutResult = vUnit,
            topLeft = Offset(leftPad + plotW - vUnit.size.width - 4.dp.toPx(), topPad + plotH - vUnit.size.height - 6.dp.toPx()),
        )

        // ECU 5,120 hPa limit rule
        val limit5120Y = yPx(5120.0)
        drawLine(
            color = colors.outlineBorder,
            start = Offset(leftPad, limit5120Y),
            end = Offset(leftPad + plotW, limit5120Y),
            strokeWidth = 1.dp.toPx(),
        )
        val limitText = textMeasurer.measure("ECU limit 5,120", limitStyle)
        drawText(
            textLayoutResult = limitText,
            topLeft = Offset(leftPad + 6.dp.toPx(), limit5120Y - limitText.size.height - 4.dp.toPx()),
        )

        if (showNativeLimit) {
            val limit2560Y = yPx(2560.0)
            drawLine(
                color = colors.warn.copy(alpha = 0.7f),
                start = Offset(leftPad, limit2560Y),
                end = Offset(leftPad + plotW, limit2560Y),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())),
            )
            val nativeText = textMeasurer.measure("Native limit 2,560", warnStyle)
            drawText(
                textLayoutResult = nativeText,
                topLeft = Offset(leftPad + 6.dp.toPx(), limit2560Y - nativeText.size.height - 4.dp.toPx()),
            )
        }

        // Helper to clip line segment y = slope * v + offset into [0..5] x [0..6000]
        fun clippedSegment(slope: Double, offset: Double): Pair<Offset, Offset>? {
            if (!slope.isFinite() || !offset.isFinite()) return null
            val pts = mutableListOf<Pair<Double, Double>>()
            for (v in listOf(0.0, xMax)) {
                val p = slope * v + offset
                if (p in 0.0..yMax) pts += v to p
            }
            if (kotlin.math.abs(slope) > 1e-9) {
                for (p in listOf(0.0, yMax)) {
                    val v = (p - offset) / slope
                    if (v in 0.0..xMax) pts += v to p
                }
            }
            val distinct = pts.sortedBy { it.first }
            if (distinct.size < 2) return null
            val first = distinct.first()
            val last = distinct.last()
            return Offset(xPx(first.first), yPx(first.second)) to Offset(xPx(last.first), yPx(last.second))
        }

        // Open file dashed line
        if (binPhysical != null) {
            clippedSegment(binPhysical.first, binPhysical.second)?.let { (a, b) ->
                drawLine(
                    color = colors.text2,
                    start = a,
                    end = b,
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx())),
                    cap = StrokeCap.Round,
                )
            }
        }

        // Proposed solid violet line + endpoint dots
        if (calcResult != null) {
            clippedSegment(calcResult.realSlopeHpaPerV, calcResult.realOffsetHpa)?.let { (a, b) ->
                drawLine(
                    color = colors.violet,
                    start = a,
                    end = b,
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            listOfNotNull(p1Point, p2Point).forEach { (v, p) ->
                if (v in 0.0..xMax && p in 0.0..yMax) {
                    drawCircle(
                        color = colors.violet,
                        radius = 4.5.dp.toPx(),
                        center = Offset(xPx(v), yPx(p)),
                    )
                }
            }
        }
    }
}
