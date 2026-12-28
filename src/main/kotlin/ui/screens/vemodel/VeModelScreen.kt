package ui.screens.vemodel

import ui.components.tqHeatFill
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberVeModelViewModel
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.model.optimizer.KfurlSelection
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.mapTableHeight
import ui.components.OriginalAndCalculated
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqShapes
import ui.components.tq.TqViewPills
import ui.components.tq.tqFocusRing
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * `Air Model -> VE Model` screen for ME7 and MED9 (`BoostVeModel` artboard).
 *
 * Views: `Measured` (RPM × manifold-pressure sample heatmap + selected-RPM load-vs-pressure chart),
 * `KFURL`, `KFPRG`, and `KFPBRK` (each showing original beside editable, paste-able calculated table),
 * pinned over one atomic `WriteBand` (`KFURL · KFPRG · KFPBRK`) writing changed maps only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VeModelScreen(viewModel: VeModelViewModel? = null) {
    val vm = viewModel ?: rememberVeModelViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.VE_MODEL)
    val nav = LocalNavigationState.current

    // The view model stays with the car; a question left open does not.
    DisposableEffect(vm) { onDispose { vm.dismissWrite() } }

    LaunchedEffect(toolLogs?.signature) {
        val logs = toolLogs
        vm.onToolLogsChanged(
            signature = logs?.signature,
            files = logs?.files.orEmpty(),
            label = logs?.label,
            hasLogs = logs != null && logs.logs.isNotEmpty()
        )
    }

    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessOutcome()
        }
    }

    val inRevLabel = (writeTarget as? WriteTarget.ToDraft)?.label ?: state.currentRevLabel ?: "file"

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp).testTag("vemodel-screen"),
        band = {
            WriteBand(
                title = "KFURL · KFPRG · KFPBRK",
                what = state.writeBandWhat,
                target = writeTarget,
                onWrite = { vm.requestWrite(writeTarget) },
                enabled = state.writeBatch.isNotEmpty(),
                reason = state.writeBandReason,
                pending = state.writeBatch.isEmpty() && (state.logsLoading || toolLogs?.readingFiles == true),
                idle = state.writeBatch.isEmpty() && state.kfurlSelection.table != null &&
                    (!state.hasLogs || state.writeBandReason == VeModelViewModel.WRITTEN_REASON),
                status = state.writeOutcome.toWriteStatus(),
                modifier = Modifier.testTag("vemodel-write-band"),
            )
        },
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TqViewPills(
                views = VeModelView.entries,
                selected = state.selectedView,
                onSelect = vm::selectView,
                label = { it.label },
                optionTag = { "vemodel-view-${it.name.lowercase()}" },
            )
            toolLogs?.let {
                Box(modifier = Modifier.widthIn(min = 260.dp, max = 560.dp)) {
                    ToolLogsBar(it)
                }
            }
        }

        if (state.logsLoading) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().testTag("vemodel-loading"))
        }

        if (state.kfurlSelection.definedTwice) {
            Spacer(Modifier.height(12.dp))
            Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth().testTag("vemodel-kfurl-twice")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        StatusDot(StatusKind.Warn, size = 8.dp)
                        Text(
                            text = VeModelViewModel.KFURL_TWICE_REASON,
                            style = TqTheme.typography.bodyMedium,
                            color = TqTheme.colors.text,
                        )
                    }
                    TqOutlineButton(
                        text = "Open Setup",
                        onClick = { nav?.openCarSection(CarSection.Setup) },
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("vemodel-open-setup"),
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        VeLogState(state)

        when (state.selectedView) {
            VeModelView.MEASURED -> VeMeasuredView(
                state = state,
                inRevLabel = inRevLabel,
                onSelectRpm = vm::selectRpm,
            )
            VeModelView.KFURL -> VeMapView(
                mapName = "KFURL",
                tagKey = "kfurl",
                missing = state.kfurlSelection is KfurlSelection.NoneDefined,
                def = state.kfurlSelection.table?.first,
                original = state.kfurlOriginal,
                calculated = state.activeKfurl,
                refusal = state.kfurlRefusal,
                needsSetupAction = state.kfurlSelection.definedTwice,
                hasManualEdits = state.hasKfurlEdits,
                edits = state.kfurlCalculated?.let { baseline ->
                    state.kfurlEdited?.let { CellEdits.between(baseline, it) }
                },
                onEdited = vm::editKfurl,
                onReset = vm::resetKfurlEdits,
                cellDiffersFromFile = vm::cellDiffersFromFile,
                onOpenSetup = { nav?.openCarSection(CarSection.Setup) },
            )
            VeModelView.KFPRG -> VeMapView(
                mapName = "KFPRG",
                tagKey = "kfprg",
                missing = state.kfprgSelection is KfurlSelection.NoneDefined,
                def = state.kfprgSelection.table?.first,
                original = state.kfprgOriginal,
                calculated = state.activeKfprg,
                refusal = state.kfprgRefusal,
                needsSetupAction = state.kfprgSelection.definedTwice || state.kfurlSelection.definedTwice ||
                    state.kfurlSelection is KfurlSelection.NoneDefined,
                hasManualEdits = state.hasKfprgEdits,
                edits = state.kfprgCalculated?.let { baseline ->
                    state.kfprgEdited?.let { CellEdits.between(baseline, it) }
                },
                onEdited = vm::editKfprg,
                onReset = vm::resetKfprgEdits,
                cellDiffersFromFile = vm::cellDiffersFromFile,
                onOpenSetup = { nav?.openCarSection(CarSection.Setup) },
            )
            VeModelView.KFPBRK -> VeMapView(
                mapName = "KFPBRK",
                tagKey = "kfpbrk",
                missing = state.kfpbrkPair == null,
                def = state.kfpbrkPair?.first,
                original = state.kfpbrkOriginal,
                calculated = state.activeKfpbrk,
                refusal = state.kfpbrkRefusal,
                needsSetupAction = state.kfurlSelection.definedTwice || state.kfurlSelection is KfurlSelection.NoneDefined,
                hasManualEdits = state.hasKfpbrkEdits,
                edits = state.kfpbrkCalculated?.let { baseline ->
                    state.kfpbrkEdited?.let { CellEdits.between(baseline, it) }
                },
                onEdited = vm::editKfpbrk,
                onReset = vm::resetKfpbrkEdits,
                cellDiffersFromFile = vm::cellDiffersFromFile,
                onOpenSetup = { nav?.openCarSection(CarSection.Setup) },
            )
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() },
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            },
        )
    }
}

/** Wide enough for a row's sample count on one line, five digits included. */
private val COUNT_COLUMN = 56.dp

@Composable
private fun VeMeasuredView(
    state: VeModelUiState,
    inRevLabel: String,
    onSelectRpm: (Int) -> Unit,
) {
    val colors = TqTheme.colors

    Plate(modifier = Modifier.fillMaxWidth().testTag("vemodel-measured-plate")) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val sideBySide = maxWidth >= 780.dp
            if (sideBySide) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    VeHeatmapPanel(
                        pressureBins = state.pressureBinsHpa,
                        rows = state.heatmapRows,
                        selectedRpm = state.selectedRpm,
                        onSelectRpm = onSelectRpm,
                        modifier = Modifier.width(420.dp),
                    )
                    VeLoadChartPanel(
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
                    VeHeatmapPanel(
                        pressureBins = state.pressureBinsHpa,
                        rows = state.heatmapRows,
                        selectedRpm = state.selectedRpm,
                        onSelectRpm = onSelectRpm,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    VeLoadChartPanel(
                        state = state,
                        inRevLabel = inRevLabel,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun VeHeatmapPanel(
    pressureBins: List<Int>,
    rows: List<VeHeatmapRow>,
    selectedRpm: Int,
    onSelectRpm: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val maxCount = remember(rows) {
        rows.flatMap { it.cellCounts }.maxOrNull()?.coerceAtLeast(1) ?: 1
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Kicker("ROWS BY MANIFOLD PRESSURE")

        // Column pressure labels
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(44.dp))
            Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                // Every other column is named, over two columns' width: all of them do not fit a 1100 px window.
                pressureBins.chunked(2).forEach { pair ->
                    Text(
                        text = pair.first().toString(),
                        style = TqTheme.typography.labelSmall,
                        color = colors.text3,
                        maxLines = 1,
                        modifier = Modifier.weight(pair.size.toFloat()),
                    )
                }
            }
            Spacer(Modifier.width(COUNT_COLUMN))
        }

        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup().testTag("vemodel-heatmap"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            rows.forEach { row ->
                val isSelected = row.rpm == selectedRpm
                val interactionSource = remember(row.rpm) { MutableInteractionSource() }
                val isHovered by interactionSource.collectIsHoveredAsState()
                val isFocused by interactionSource.collectIsFocusedAsState()
                val rowBg = when {
                    isSelected -> colors.violetFill
                    isHovered -> colors.controlHover
                    else -> Color.Transparent
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 6.dp)
                        .clip(TqShapes.Chip)
                        .background(rowBg)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .selectable(
                            selected = isSelected,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.RadioButton,
                            onClick = { onSelectRpm(row.rpm) },
                        )
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                        .semantics { contentDescription = "${row.rpm} rpm, ${row.totalSamples} samples" }
                        .testTag("vemodel-rpm-row-${row.rpm}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = row.rpm.toString(),
                        style = TqTheme.typography.monoNumbers,
                        color = if (isSelected) colors.text else colors.text2,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(40.dp).padding(end = 6.dp),
                    )
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        row.cellCounts.forEach { count ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(14.dp)
                                    .background(
                                        if (count > 0) tqHeatFill(count.toDouble(), 0.0, maxCount.toDouble(), colors)
                                        else Color.Transparent
                                    )
                                    .border(0.5.dp, colors.rowLine)
                            )
                        }
                    }
                    Text(
                        text = if (row.totalSamples > 0) row.totalSamples.toString() else "0",
                        style = TqTheme.typography.monoNumbers,
                        color = if (row.totalSamples > 0) colors.text2 else colors.text3,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.width(COUNT_COLUMN).padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun VeLoadChartPanel(
    state: VeModelUiState,
    inRevLabel: String,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${state.selectedRpm} rpm",
                style = TqTheme.typography.titleLarge,
                color = colors.text,
                modifier = Modifier.testTag("vemodel-chart-rpm"),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Canvas(modifier = Modifier.size(8.dp)) {
                        drawCircle(color = colors.text, radius = 3.5.dp.toPx())
                    }
                    Text("Measured", style = TqTheme.typography.bodySmall, color = colors.text2)
                }
                // Without a KFURL in the file there is no line to name.
                if (state.loadCurve?.inFileLine.orEmpty().isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Canvas(modifier = Modifier.width(18.dp).height(8.dp)) {
                            drawLine(
                                color = colors.text2,
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = 2.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
                            )
                        }
                        Text("In $inRevLabel", style = TqTheme.typography.bodySmall, color = colors.text2)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Canvas(modifier = Modifier.width(18.dp).height(8.dp)) {
                            drawLine(
                                color = colors.violet,
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = 2.5.dp.toPx(),
                            )
                        }
                        Text("Fitted", style = TqTheme.typography.bodySmall, color = colors.text)
                    }
                }
            }
        }

        val curve = state.loadCurve
        if (curve == null || (!state.hasLogs && !state.logsLoading)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .border(1.dp, colors.line, TqShapes.Chip)
                    .testTag("vemodel-empty-chart"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (state.logsLoading) "Reading logs…" else "No logs yet",
                    style = TqTheme.typography.bodyMedium,
                    color = colors.text3,
                )
            }
        } else {
            VeLoadCurveCanvas(
                curve = curve,
                modifier = Modifier.fillMaxWidth().height(340.dp).testTag("vemodel-load-chart"),
            )
        }
    }
}

@Composable
private fun VeLoadCurveCanvas(
    curve: VeLoadCurveData,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val axisStyle = TqTheme.typography.monoNumbers.copy(color = colors.chartAxis)
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier) {
        val leftPad = 48.dp.toPx()
        val rightPad = 16.dp.toPx()
        val topPad = 14.dp.toPx()
        val bottomPad = 28.dp.toPx()
        val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
        val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

        val xMax = curve.maxPressureHpa.coerceAtLeast(400.0)
        val yMax = curve.maxLoadPct.coerceAtLeast(100.0)

        fun xPx(p: Double): Float = leftPad + (p.coerceIn(0.0, xMax) / xMax).toFloat() * plotW
        fun yPx(rl: Double): Float = topPad + plotH - (rl.coerceIn(0.0, yMax) / yMax).toFloat() * plotH

        // Horizontal gridlines & Y ticks
        val ySteps = 5
        for (i in 0..ySteps) {
            val v = yMax * i / ySteps
            val y = yPx(v)
            drawLine(colors.chartGrid, Offset(leftPad, y), Offset(leftPad + plotW, y), strokeWidth = 1.dp.toPx())
            val measured = textMeasurer.measure(String.format(Locale.US, "%.0f", v), axisStyle)
            drawText(measured, topLeft = Offset(leftPad - measured.size.width - 8.dp.toPx(), y - measured.size.height / 2f))
        }

        // X ticks
        val xSteps = 6
        for (i in 0..xSteps) {
            val v = xMax * i / xSteps
            val x = xPx(v)
            val measured = textMeasurer.measure(String.format(Locale.US, "%,.0f", v), axisStyle)
            drawText(measured, topLeft = Offset(x - measured.size.width / 2f, topPad + plotH + 8.dp.toPx()))
        }

        // Unit captions
        drawText(textMeasurer.measure("% load", axisStyle), topLeft = Offset(leftPad + 6.dp.toPx(), topPad + 2.dp.toPx()))
        val xUnit = textMeasurer.measure("hPa in the manifold", axisStyle)
        drawText(
            xUnit,
            topLeft = Offset(leftPad + plotW - xUnit.size.width - 4.dp.toPx(), topPad + plotH - xUnit.size.height - 6.dp.toPx()),
        )

        fun drawSeries(points: List<Pair<Double, Double>>, color: Color, widthDp: Float, dashed: Boolean) {
            if (points.size < 2) return
            val path = Path()
            points.forEachIndexed { idx, (p, rl) ->
                val pt = Offset(xPx(p), yPx(rl))
                if (idx == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
            }
            drawPath(
                path = path,
                color = color,
                style = Stroke(
                    width = widthDp.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx())) else null,
                ),
            )
        }

        drawSeries(curve.inFileLine, colors.text2, widthDp = 2f, dashed = true)
        drawSeries(curve.fittedLine, colors.violet, widthDp = 2.5f, dashed = false)

        for ((p, rl) in curve.measuredPoints) {
            if (p in 0.0..xMax && rl in 0.0..yMax) {
                drawCircle(color = colors.text, radius = 3.5.dp.toPx(), center = Offset(xPx(p), yPx(rl)))
            }
        }
    }
}

@Composable
private fun VeMapView(
    mapName: String,
    tagKey: String,
    missing: Boolean,
    def: TableDefinition?,
    original: Map3d?,
    calculated: Map3d?,
    refusal: String?,
    needsSetupAction: Boolean,
    hasManualEdits: Boolean,
    edits: CellEdits?,
    onEdited: (Map3d) -> Unit,
    onReset: () -> Unit,
    cellDiffersFromFile: (TableDefinition, Double, Double) -> Boolean,
    onOpenSetup: () -> Unit,
) {
    val colors = TqTheme.colors

    if (missing) {
        Plate(modifier = Modifier.fillMaxWidth().testTag("vemodel-$tagKey-missing")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$mapName is not in this definition",
                    style = TqTheme.typography.bodyMedium,
                    color = colors.text2,
                )
                TqOutlineButton(
                    text = "Open Setup",
                    onClick = onOpenSetup,
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("vemodel-$tagKey-open-setup"),
                )
            }
        }
        return
    }

    if (refusal != null) {
        Plate(modifier = Modifier.fillMaxWidth().testTag("vemodel-$tagKey-refusal-plate")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    StatusDot(StatusKind.Warn, size = 8.dp)
                    Text(
                        text = refusal,
                        style = TqTheme.typography.bodyMedium,
                        color = colors.warn,
                        modifier = Modifier.testTag("vemodel-$tagKey-refusal"),
                    )
                }
                if (needsSetupAction) {
                    TqOutlineButton(
                        text = "Open Setup",
                        onClick = onOpenSetup,
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("vemodel-$tagKey-open-setup"),
                    )
                }
            }
            if (original != null && original.zAxis.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "$mapName (Original)",
                    style = TqTheme.typography.labelMedium,
                    color = colors.text2,
                )
                Spacer(Modifier.height(6.dp))
                MapTable(
                    map = original,
                    editable = false,
                    testTagPrefix = "vemodel-$tagKey-original",
                )
            }
        }
        return
    }

    Plate(modifier = Modifier.fillMaxWidth().testTag("vemodel-$tagKey-plate")) {
        val rows = maxOf(original?.zAxis?.size ?: 0, calculated?.zAxis?.size ?: 0).coerceAtLeast(1)
        val tableHeight = mapTableHeight(rows) + 40.dp
        OriginalAndCalculated(
            name = mapName,
            original = original,
            calculated = calculated,
            onEdited = onEdited,
            onReset = if (hasManualEdits) onReset else null,
            edits = edits,
            tag = "vemodel-$tagKey",
            modifier = Modifier.fillMaxWidth().height(tableHeight),
            ringed = { r, c ->
                val orig = original?.zAxis?.getOrNull(r)?.getOrNull(c)
                val cur = calculated?.zAxis?.getOrNull(r)?.getOrNull(c)
                def != null && orig != null && cur != null && cellDiffersFromFile(def, orig, cur)
            },
        )
    }
}

/** What the logs are doing, on every view: without it an empty calculated table gives no cause. */
@Composable
private fun VeLogState(state: VeModelUiState) {
    val colors = TqTheme.colors
    if (state.logError != null) {
        Plate(modifier = Modifier.fillMaxWidth().testTag("vemodel-log-error")) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusDot(StatusKind.Bad, size = 8.dp)
                Text(
                    text = state.logError,
                    style = TqTheme.typography.bodySmall,
                    color = colors.bad,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    val waiting = when {
        state.logError != null -> null
        state.selectedView == VeModelView.MEASURED -> null
        state.logsLoading -> "Reading logs…"
        !state.hasLogs -> "No logs yet"
        else -> null
    }
    if (waiting != null) {
        Text(
            text = waiting,
            style = TqTheme.typography.bodySmall,
            color = colors.text3,
            modifier = Modifier.padding(bottom = 8.dp).testTag("vemodel-log-state"),
        )
    }
}
