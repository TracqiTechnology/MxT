package ui.screens.ldrpid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.math.CellEdits
import domain.model.ldrpid.UnderboostFault
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.OriginalAndCalculated
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqChip
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.screens.logs.ToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.roundToInt

private val FAULT_CHART_HEIGHT = 260.dp
private val FAULT_FIELD_WIDTH = 152.dp
private val FAULT_SIDE_BY_SIDE_BREAKPOINT = 1180.dp

@Composable
internal fun FaultsView(
    state: LdrpidUiState,
    vm: LdrpidViewModel
) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    val analysis = state.faultAnalysis
    val maps = state.faultMaps

    Column(
        modifier = Modifier.fillMaxWidth().testTag("ldrpid-faults-root"),
        verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)
    ) {
        if (analysis != null && analysis.curvePoints.isNotEmpty()) {
            val tdldraLine = state.currentTdldraSeconds
            val minX = analysis.curvePoints.first().first
            val maxX = analysis.curvePoints.last().first
            val series = buildList {
                if (tdldraLine != null && tdldraLine.isFinite()) {
                    add(
                        ChartSeries(
                            name = "TDLDRA",
                            points = listOf(minX to tdldraLine, maxX to tdldraLine),
                            color = colors.amber,
                            dashed = true
                        )
                    )
                }
                add(
                    ChartSeries(
                        name = "Logged",
                        points = analysis.curvePoints,
                        color = colors.violet,
                        showPoints = true
                    )
                )
            }
            Plate(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
                    Kicker("Time to boost")
                    LineChart(
                        series = series,
                        xAxisLabel = "rpm",
                        yAxisLabel = "s until within ${formatHpa(analysis.edldrpUsedHpa)} hPa",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(FAULT_CHART_HEIGHT)
                            .testTag("ldrpid-faults-chart")
                    )
                }
            }
        }

        val hasNd = maps.ndldrapu != null
        val hasConstants = maps.tdldra != null || maps.edldrp != null || maps.sdldrl != null

        if (hasNd || hasConstants) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val sideBySide = hasNd && hasConstants && maxWidth >= FAULT_SIDE_BY_SIDE_BREAKPOINT
                if (sideBySide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4),
                        verticalAlignment = Alignment.Top
                    ) {
                        NdldrapuPlate(state, vm, Modifier.weight(1.3f))
                        FaultConstantsPlate(state, vm, Modifier.weight(1f))
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)
                    ) {
                        if (hasNd) NdldrapuPlate(state, vm, Modifier.fillMaxWidth())
                        if (hasConstants) FaultConstantsPlate(state, vm, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun NdldrapuPlate(
    state: LdrpidUiState,
    vm: LdrpidViewModel,
    modifier: Modifier
) {
    val original = state.faultMaps.ndldrapu?.second ?: return
    val calculated = state.currentNdldrapu ?: original
    val proposed = state.faultAnalysis?.proposedNdldrapu ?: original
    val edits = remember(state.editedNdldrapu, proposed) {
        state.editedNdldrapu?.let { CellEdits.between(proposed, it) }
    }
    Plate(modifier) {
        OriginalAndCalculated(
            name = "NDLDRAPU",
            original = original,
            calculated = calculated,
            onEdited = vm::editNdldrapu,
            onReset = vm::resetNdldrapu.takeIf { state.editedNdldrapu != null },
            tag = "ldrpid-faults-ndldrapu",
            decimals = 0,
            ringed = { row, col ->
                original.zAxis.getOrNull(row)?.getOrNull(col) != calculated.zAxis.getOrNull(row)?.getOrNull(col)
            },
            edits = edits
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaultConstantsPlate(
    state: LdrpidUiState,
    vm: LdrpidViewModel,
    modifier: Modifier
) {
    val maps = state.faultMaps
    val analysis = state.faultAnalysis
    Plate(modifier.testTag("ldrpid-faults-constants")) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
            Kicker("Underboost fault")
            maps.tdldra?.let { (_, map) ->
                val fileVal = UnderboostFault.scalarValue(map)
                val proposed = analysis?.proposedTdldraSeconds ?: fileVal
                FaultConstantRow(
                    symbol = "TDLDRA",
                    unit = "s",
                    fileLabel = fileVal?.let(::formatSeconds).orEmpty(),
                    valueText = state.tdldraText ?: proposed?.let(::formatSeconds).orEmpty(),
                    isTyped = state.tdldraText != null,
                    onValueChange = vm::editTdldra,
                    onReset = vm::resetTdldra,
                    tag = "ldrpid-faults-tdldra"
                )
            }
            maps.edldrp?.let { (_, map) ->
                val fileVal = UnderboostFault.scalarValue(map)
                val proposed = analysis?.proposedEdldrpHpa ?: fileVal
                FaultConstantRow(
                    symbol = "EDLDRP",
                    unit = "hPa",
                    fileLabel = fileVal?.let(::formatHpa).orEmpty(),
                    valueText = state.edldrpText ?: proposed?.let(::formatHpa).orEmpty(),
                    isTyped = state.edldrpText != null,
                    onValueChange = vm::editEdldrp,
                    onReset = vm::resetEdldrp,
                    tag = "ldrpid-faults-edldrp"
                )
            }
            maps.sdldrl?.let { (_, map) ->
                val fileVal = UnderboostFault.scalarValue(map)
                val proposed = analysis?.proposedSdldrlPct ?: fileVal
                FaultConstantRow(
                    symbol = "SDLDRL",
                    unit = "%",
                    fileLabel = fileVal?.let(::formatSeconds).orEmpty(),
                    valueText = state.sdldrlText ?: proposed?.let(::formatSeconds).orEmpty(),
                    isTyped = state.sdldrlText != null,
                    onValueChange = vm::editSdldrl,
                    onReset = vm::resetSdldrl,
                    tag = "ldrpid-faults-sdldrl"
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaultConstantRow(
    symbol: String,
    unit: String,
    fileLabel: String,
    valueText: String,
    isTyped: Boolean,
    onValueChange: (String) -> Unit,
    onReset: () -> Unit,
    tag: String
) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
        verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(symbol, style = typography.bodyMedium, color = colors.text)
                if (isTyped) {
                    TqChip("By hand", ChipKind.Warn, small = true, modifier = Modifier.testTag("$tag-by-hand"))
                }
            }
            Text("In file $fileLabel $unit", style = typography.monoNumbers, color = colors.text3)
        }
        TqPillField(
            value = valueText,
            onValueChange = onValueChange,
            trailing = { Text(unit, style = typography.monoNumbers, color = colors.text3) },
            modifier = Modifier.width(FAULT_FIELD_WIDTH).testTag(tag)
        )
        if (isTyped) {
            TqOutlineButton(
                text = "Reset",
                onClick = onReset,
                size = TqButtonSize.SMALL,
                modifier = Modifier.testTag("$tag-reset")
            )
        }
    }
}

@Composable
internal fun FaultsWriteBand(
    state: LdrpidUiState,
    target: WriteTarget,
    vm: LdrpidViewModel,
    toolLogs: ToolLogs?
) {
    val plan = state.faultWritePlan
    val readyNames = (plan as? UnderboostFault.WritePlan.Ready)?.names.orEmpty()
    val title = if (readyNames.isNotEmpty()) readyNames.joinToString(" · ") else "Underboost fault"
    val what = when (readyNames.size) {
        0 -> "Underboost fault"
        1 -> readyNames.single()
        else -> "${readyNames.size} maps"
    }
    val reason = state.writeBlockReason ?: (plan as? UnderboostFault.WritePlan.Refused)?.reason
    val analysis = state.faultAnalysis
    val baro = analysis?.medianBaroHpa ?: 1000.0
    val values = buildList {
        if ("NDLDRAPU" in readyNames) {
            val origNd = state.faultMaps.ndldrapu?.second
            val curNd = state.currentNdldrapu
            if (origNd != null && curNd != null) {
                val before = UnderboostFault.lookupByBaro(origNd, baro)
                val after = UnderboostFault.lookupByBaro(curNd, baro)
                add(WriteBandValue("Checked from", formatRpm(before), formatRpm(after), "rpm"))
            }
        }
        if ("TDLDRA" in readyNames) {
            val origTd = state.faultMaps.tdldra?.second?.let(UnderboostFault::scalarValue)
            val curTd = state.currentTdldraSeconds
            if (origTd != null && curTd != null) {
                add(WriteBandValue("Short for", formatSeconds(origTd), formatSeconds(curTd), "s"))
            }
        }
    }
    WriteBand(
        title = title,
        what = what,
        target = target,
        onWrite = { vm.requestFaultWrite(target) },
        modifier = Modifier.testTag("ldrpid-faults-write-band"),
        enabled = plan is UnderboostFault.WritePlan.Ready && !state.showProgress && reason == null,
        pending = state.showProgress,
        values = values,
        reason = reason,
        status = state.faultWriteOutcome.toWriteStatus(),
        idle = plan is UnderboostFault.WritePlan.Unchanged && reason == null,
        closingLogs = toolLogs
    )
}

@Composable
internal fun ConfirmFaultWrite(
    pending: PendingFaultWrite,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pending.title) },
        text = { Text(pending.message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Yes") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("No") } }
    )
}

private fun formatRpm(value: Double): String = "%,d".format(Locale.US, value.roundToInt())
private fun formatHpa(value: Double): String = "%.0f".format(Locale.ROOT, value)
private fun formatSeconds(value: Double): String = "%.2f".format(Locale.ROOT, value)
