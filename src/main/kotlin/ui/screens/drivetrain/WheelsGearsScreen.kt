package ui.screens.drivetrain

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberWheelsGearsViewModel
import domain.math.map.Map3d
import domain.model.drivetrain.RoadSpeedSource
import domain.model.drivetrain.WheelsGears
import domain.model.drivetrain.WheelsGearsPlan
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.navigation.LocalCarFlow
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqShapes
import ui.components.tq.TqTableRowDivider
import ui.screens.enginespeed.SettingsPlate
import ui.screens.enginespeed.SettingsRow
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Tyre circumference scaling (`AIMVM`, read-only `CWGGVFZG`) and gear-detection thresholds (`NVQUOT1O`..`6U`). */
@Composable
fun WheelsGearsScreen(onOpenSetup: () -> Unit = {}) {
    val viewModel = rememberWheelsGearsViewModel()
    val state by viewModel.state.collectAsState()
    val view = state.view
    val edits = state.edits
    val toolLogs = rememberToolLogs(LogTool.GEARS)

    LaunchedEffect(toolLogs?.signature) {
        if (toolLogs != null) {
            viewModel.setLogs(toolLogs.signature, toolLogs.logs)
        } else {
            viewModel.setLogs("", emptyList())
        }
    }

    val pageModifier = Modifier.padding(20.dp).testTag("wheels-gears-page")
    if (view == null) {
        Column(pageModifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(
                if (state.loading) "Loading…" else state.reason.orEmpty(),
                color = TqTheme.colors.text2,
            )
        }
        return
    }

    val plan = view.plan
    val restNames = buildList {
        if (WheelsGears.AIMVM in view.present) add(WheelsGears.AIMVM)
        if (plan.hasAllGearThresholds) add("NVQUOT × 12")
        else if (plan.hasAnyGearThresholds) {
            val presentCount = WheelsGears.GEAR_COUNT * 2 - plan.missingGearThresholds.size
            add("NVQUOT × $presentCount")
        }
    }
    val groupedChanges = groupChangeNames(state.changes)
    val status = when (val outcome = state.outcome) {
        BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        null -> null
    }

    PageWithWriteBand(
        modifier = pageModifier,
        band = {
            val changes = state.changes
            val idle = changes.isEmpty() && state.reason == null
            val pending = state.loading || state.busy || (idle && view.logsLoading)
            if (idle && status == null && (pending || LocalCarFlow.current.closing == null)) {
                WheelsRestBand(restNames.joinToString(" · "), bandValues(plan), Modifier.testTag("wheels-gears-page-write-band"))
            } else {
                WriteBand(
                    title = groupedChanges.ifEmpty { restNames }.joinToString(" · "),
                    modifier = Modifier.testTag("wheels-gears-page-write-band"),
                    what = when (changes.size) {
                        0 -> "maps"
                        1 -> changes.single()
                        else -> "${changes.size} maps"
                    },
                    target = state.target,
                    onWrite = { viewModel.submitWrite(state.target) },
                    enabled = state.canWrite,
                    idle = idle,
                    pending = pending,
                    reason = state.reason,
                    status = status,
                    values = bandValues(plan),
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (plan.hasAllGearThresholds && toolLogs != null) {
                ToolLogsBar(
                    logs = toolLogs,
                    facts = when {
                        view.logsLoading -> "Reading gear ratios…"
                        plan.detection.endpointCount > 0 -> "${NumberFormat.getIntegerInstance(Locale.US).format(plan.detection.endpointCount)} steady points"
                        else -> null
                    },
                )
            }

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 960.dp
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        WheelsPlate(plan, view, viewModel, Modifier.weight(0.40f))
                        GearsBlock(plan, edits.thresholds.keys, viewModel, onOpenSetup, Modifier.weight(0.60f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        WheelsPlate(plan, view, viewModel, Modifier.fillMaxWidth())
                        GearsBlock(plan, edits.thresholds.keys, viewModel, onOpenSetup, Modifier.fillMaxWidth())
                    }
                }
            }

            view.metadataError?.let { err ->
                Row(
                    modifier = Modifier.testTag("wheels-metadata-error"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusDot(StatusKind.Warn)
                    Text(err, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
                }
            }
            if (view.logErrorCount > 0) {
                Text(
                    "${view.logErrorCount} ${if (view.logErrorCount == 1) "log" else "logs"} could not be read",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.warn,
                    modifier = Modifier.testTag("gears-log-errors"),
                )
            }
            if (plan.roadSpeedSource.scalesWithAimvm && view.unscaledHistoryCount > 0) {
                Text(
                    "${view.unscaledHistoryCount} ${if (view.unscaledHistoryCount == 1) "revision" else "revisions"} without readable AIMVM; scaled from current file",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text2,
                    modifier = Modifier.testTag("gears-history-fallback"),
                )
            }
        }
    }
}

@Composable
private fun WheelsPlate(
    plan: WheelsGearsPlan,
    view: WheelsGearsView,
    viewModel: WheelsGearsViewModel,
    modifier: Modifier,
) {
    SettingsPlate("Wheels", modifier) {
        if (WheelsGears.AIMVM !in view.present) {
            Text(
                "AIMVM is not in this definition",
                style = TqTheme.typography.bodySmall,
                color = TqTheme.colors.text2,
                modifier = Modifier.testTag("wheels-aimvm-missing"),
            )
        } else {
            TyreRow(
                label = "File is set for",
                value = plan.fileTyreText,
                typed = false,
                invalid = plan.fileTyreInvalid,
                tag = "wheels-file-tyre",
                onTyped = viewModel::fileTyre,
            )
            TyreRow(
                label = "On the car",
                value = plan.fittedTyreText,
                typed = plan.fittedTyreText.trim() != plan.fileTyreText.trim() && plan.fittedCircumferenceMm != null,
                invalid = plan.fittedTyreInvalid,
                tag = "wheels-fitted-tyre",
                onTyped = viewModel::fittedTyre,
            )
            TqTableRowDivider()
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Rolling circumference", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text, modifier = Modifier.weight(1f))
                val circ = plan.fittedCircumferenceMm ?: plan.fileCircumferenceMm
                Text(
                    circ?.let { NumberFormat.getIntegerInstance(Locale.US).format(it.roundToInt()) } ?: "—",
                    style = TqTheme.typography.monoNumbers,
                    color = TqTheme.colors.text,
                    modifier = Modifier.testTag("wheels-circumference"),
                )
                Text("mm", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3, modifier = Modifier.width(48.dp))
            }
            TqTableRowDivider()
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Speed pulses", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text, modifier = Modifier.weight(1f))
                Text(
                    pulses(plan.proposedAimvm),
                    style = TqTheme.typography.monoNumbers,
                    color = TqTheme.colors.text,
                    modifier = Modifier.testTag("wheels-pulses"),
                )
                Text("per m", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3, maxLines = 1, softWrap = false, modifier = Modifier.width(48.dp))
            }
            TqTableRowDivider()
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Road speed", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
                Row(
                    modifier = Modifier.weight(1f).testTag("wheels-speed-source"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    val (dot, label) = speedSourceBadge(plan.roadSpeedSource)
                    if (dot != null) StatusDot(dot, size = 7.dp)
                    Text(
                        label,
                        style = TqTheme.typography.bodySmall,
                        color = if (plan.roadSpeedSource.isCanOnly) TqTheme.colors.warn else TqTheme.colors.text2,
                    )
                }
            }
        }
    }
}

@Composable
private fun TyreRow(
    label: String,
    value: String,
    typed: Boolean,
    invalid: Boolean,
    tag: String,
    onTyped: (String) -> Unit,
) {
    SettingsRow(label) {
        val borderColor = when {
            invalid -> TqTheme.colors.coral
            typed -> TqTheme.colors.amber
            else -> null
        }
        TqPillField(
            value = value,
            onValueChange = onTyped,
            placeholder = "225/45 R17",
            modifier = Modifier.width(156.dp)
                .then(if (borderColor != null) Modifier.border(1.5.dp, borderColor, TqShapes.Pill) else Modifier)
                .testTag(tag),
        )
    }
}

@Composable
private fun GearsBlock(
    plan: WheelsGearsPlan,
    typedThresholds: Set<String>,
    viewModel: WheelsGearsViewModel,
    onOpenSetup: () -> Unit,
    modifier: Modifier,
) {
    if (!plan.hasAllGearThresholds) {
        Plate(modifier.testTag("gears-missing-plate")) {
            val title = if (!plan.hasAnyGearThresholds) {
                "NVQUOT1O … NVQUOT6U are not in this definition"
            } else {
                "${plan.missingGearThresholds.size} gear thresholds not in this definition: ${plan.missingGearThresholds.joinToString(", ")}"
            }
            Text(title, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
            TqOutlineButton(
                text = "Open Setup",
                onClick = onOpenSetup,
                small = true,
                modifier = Modifier.testTag("gears-open-setup"),
            )
        }
        return
    }

    val hasAnyLogged = plan.detection.logged.any { it != null }
    val gearLabels = listOf("1st", "2nd", "3rd", "4th", "5th", "6th")
    val xAxis = Array(WheelsGears.GEAR_COUNT) { (it + 1).toDouble() }
    val loggedRow = Array(WheelsGears.GEAR_COUNT) { g -> plan.detection.logged[g] ?: Double.NaN }
    val upperRow = Array(WheelsGears.GEAR_COUNT) { g -> plan.gears[g].proposedUpper ?: 0.0 }
    val lowerRow = Array(WheelsGears.GEAR_COUNT) { g -> plan.gears[g].proposedLower ?: 0.0 }

    val map = if (hasAnyLogged) {
        Map3d(
            xAxis = xAxis,
            yAxis = arrayOf(0.0, 1.0, 2.0),
            zAxis = arrayOf(loggedRow, upperRow, lowerRow),
        )
    } else {
        Map3d(
            xAxis = xAxis,
            yAxis = arrayOf(0.0, 1.0),
            zAxis = arrayOf(upperRow, lowerRow),
        )
    }
    val rowLabels = if (hasAnyLogged) listOf("Logged", "Upper", "Lower") else listOf("Upper", "Lower")
    val warnTint = TqTheme.colors.warn.copy(alpha = 0.25f)

    Plate(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Kicker("Gear detection · rpm per km/h", Modifier.weight(1f))
            if (plan.outsideCount > 0) {
                Text(
                    "${plan.outsideCount} ${if (plan.outsideCount == 1) "gear" else "gears"} outside their band",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.warn,
                    modifier = Modifier.testTag("gears-outside-count"),
                )
            }
            if (typedThresholds.isNotEmpty()) {
                Text(
                    "${typedThresholds.size} by hand",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text2,
                    modifier = Modifier.testTag("gears-typed-count"),
                )
                TqOutlineButton(
                    text = "Reset",
                    onClick = viewModel::resetThresholds,
                    small = true,
                    modifier = Modifier.testTag("gears-reset"),
                )
            }
        }

        Spacer(Modifier.height(MxtDimens.space3))

        MapTable(
            map = map,
            testTagPrefix = "nvquot",
            decimals = 1,
            rowLabels = rowLabels,
            columnLabels = gearLabels,
            cellColorProvider = { row, col ->
                if (hasAnyLogged && row == 0 && plan.gears[col].isOutside) warnTint else null
            },
            ringed = { row, col ->
                val bandRow = if (hasAnyLogged) row - 1 else row
                if (bandRow < 0) false
                else {
                    val band = plan.gears[col]
                    val pu = band.proposedUpper
                    val fu = band.fileUpper
                    val pl = band.proposedLower
                    val fl = band.fileLower
                    if (bandRow == 0) pu != null && fu != null && abs(pu - fu) > 0.005
                    else pl != null && fl != null && abs(pl - fl) > 0.005
                }
            },
            typed = { row, col ->
                val bandRow = if (hasAnyLogged) row - 1 else row
                when (bandRow) {
                    0 -> WheelsGears.upperName(col) in typedThresholds
                    1 -> WheelsGears.lowerName(col) in typedThresholds
                    else -> false
                }
            },
            onCellsCommitted = { cells ->
                cells.forEach { cell ->
                    val bandRow = if (hasAnyLogged) cell.row - 1 else cell.row
                    if (bandRow < 0) return@forEach
                    val name = if (bandRow == 0) WheelsGears.upperName(cell.column) else WheelsGears.lowerName(cell.column)
                    viewModel.threshold(name, cell.value)
                }
            },
        )
    }
}

@Composable
private fun WheelsRestBand(names: String, values: List<WriteBandValue>, modifier: Modifier) {
    val colors = TqTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(colors.band1, colors.band2)), TqShapes.Plate)
            .border(1.dp, colors.bandEdge, TqShapes.Plate)
            .clip(TqShapes.Plate)
            .padding(horizontal = 24.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(names, style = TqTheme.typography.titleMedium, color = colors.text)
        values.forEach { v ->
            Column {
                v.label?.let { Kicker(it) }
                Text("${v.after} ${v.unit}".trim(), style = TqTheme.typography.monoNumbers, color = colors.text)
            }
        }
    }
}

private fun speedSourceBadge(source: RoadSpeedSource): Pair<StatusKind?, String> = when (source) {
    RoadSpeedSource.PULSES -> StatusKind.Ok to "Pulses"
    RoadSpeedSource.CAN_CLUSTER -> StatusKind.Warn to "CAN · AIMVM has no effect (cluster)"
    RoadSpeedSource.CAN_ABS -> StatusKind.Warn to "CAN · AIMVM has no effect (ABS)"
    RoadSpeedSource.CAN_CLUSTER_OR_ABS -> StatusKind.Warn to "CAN · AIMVM has no effect"
    RoadSpeedSource.CAN_CONDITIONAL -> StatusKind.Warn to "CAN if cluster reports, else pulses"
    RoadSpeedSource.UNKNOWN -> StatusKind.Warn to "Unknown · CWGGVFZG not in definition"
}

internal fun groupChangeNames(names: List<String>): List<String> {
    val nvquotCount = names.count { it.startsWith("NVQUOT") }
    val others = names.filterNot { it.startsWith("NVQUOT") }
    return if (nvquotCount > 0) others + "NVQUOT × $nvquotCount" else others
}

private fun pulses(value: Double?): String =
    if (value == null || !value.isFinite()) "—"
    else DecimalFormat("0.000", DecimalFormatSymbols(Locale.ROOT)).format(value)

private fun bandValues(plan: WheelsGearsPlan): List<WriteBandValue> {
    val before = plan.fileAimvm?.let(::pulses) ?: return emptyList()
    val after = plan.proposedAimvm?.let(::pulses) ?: before
    return listOf(
        WriteBandValue(
            label = "Speed pulses",
            before = before.takeIf { it != after },
            after = after,
            unit = "per m",
        ),
    )
}
