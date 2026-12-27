package ui.screens.range

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import di.rememberRangeViewModel
import domain.model.range.RangeAxisChange
import domain.model.range.RangeChangePoint
import domain.model.range.RangeKindChange
import domain.model.range.RangeText
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapAxis
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.screens.dualinjection.MissingDefinitionPlate
import ui.screens.dualinjection.shownRevisionLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.components.tq.TqShapes
import ui.theme.TqTheme

private val TICK_COLUMN = 48.dp
private val NUMBER_COLUMN = 112.dp
private val ROW_LABEL_COLUMN = 92.dp

/**
 * MED17 Range: the load and rpm axes the logs run past, the breakpoints each one gets and what that changes, above
 * the write band that moves every ticked axis with all of its maps.
 */
@Composable
fun RangeScreen(
    viewModel: RangeViewModel? = null,
    onOpenSetup: (() -> Unit)? = null,
) {
    val vm = viewModel ?: rememberRangeViewModel()
    val state by vm.uiState.collectAsState()
    val colors = TqTheme.colors
    val toolLogs = rememberToolLogs(LogTool.RANGE)
    val writeTarget = rememberWriteTarget()

    LaunchedEffect(vm, toolLogs?.signature) {
        toolLogs?.let { vm.syncLogs(it.signature, it.files) }
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccess()
        }
    }

    val logNotice = when {
        toolLogs == null || (toolLogs.readingFiles && toolLogs.files.isEmpty()) -> null
        toolLogs.sameEcuAvailable.values.flatten().isEmpty() -> "No logs yet"
        toolLogs.files.isEmpty() -> "No logs selected"
        else -> null
    }
    val revision = shownRevisionLabel(writeTarget)

    PageWithWriteBand(
        modifier = Modifier.testTag("range-page"),
        band = {
            if (logNotice == null && state.missingAll == null) {
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    WriteBand(
                        title = "Axes",
                        what = state.writeWhat,
                        target = writeTarget,
                        onWrite = { vm.requestWrite(writeTarget) },
                        enabled = state.axisCount > 0,
                        reason = state.reason,
                        status = state.writeOutcome?.toStatus(),
                        modifier = Modifier.testTag("range-write-band"),
                    )
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            toolLogs?.let { ToolLogsBar(it) }
            if (state.readingLogs) {
                Text(
                    "Reading logs…",
                    style = TqTheme.typography.bodyMedium, color = colors.text2,
                    modifier = Modifier.testTag("range-reading-logs"),
                )
            }
            if (state.unreadLogs.isNotEmpty()) {
                Text(
                    "No load or rpm read from ${state.unreadLogs.joinToString()}",
                    style = TqTheme.typography.bodyMedium, color = colors.warn,
                    modifier = Modifier.testTag("range-unread-logs"),
                )
            }

            when {
                state.reading -> Text(
                    "Reading the BIN…",
                    style = TqTheme.typography.bodyMedium, color = colors.text2,
                    modifier = Modifier.testTag("range-reading"),
                )
                state.missingAll != null -> MissingDefinitionPlate(state.missingAll.orEmpty(), onOpenSetup)
                logNotice != null -> Text(
                    logNotice,
                    style = TqTheme.typography.bodyMedium, color = colors.text2,
                    modifier = Modifier.testTag("range-no-logs"),
                )
                else -> {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth >= 960.dp) {
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                                AxesPlate(state, revision, vm, Modifier.weight(2f))
                                state.selected?.let { SelectedPlate(it, vm, Modifier.weight(1f)) }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                AxesPlate(state, revision, vm, Modifier.fillMaxWidth())
                                state.selected?.let { SelectedPlate(it, vm, Modifier.fillMaxWidth()) }
                            }
                        }
                    }
                    state.selected?.let { selected ->
                        BreakpointsPlate(selected, revision, vm)
                        PreviewPlate(selected)
                    }
                }
            }
        }
    }

    state.pending?.let { pending ->
        AlertDialog(
            onDismissRequest = vm::dismissWrite,
            shape = TqShapes.Plate,
            containerColor = colors.plate1,
            title = { Text(pending.title, style = TqTheme.typography.titleMedium, color = colors.text) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pending.changes.forEach { (axis, change) ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Kicker(axis)
                            ChangeLines(change, "range-question")
                        }
                    }
                }
            },
            confirmButton = {
                TqPrimaryButton(
                    "Yes", onClick = vm::confirmWrite, size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("write-confirm-yes"),
                )
            },
            dismissButton = { TqOutlineButton("No", onClick = vm::dismissWrite, size = TqButtonSize.MEDIUM) },
        )
    }
}

private fun BinWriteOutcome.toStatus(): BinWriteStatus = when (this) {
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

@Composable
private fun AxesPlate(state: RangeUiState, revision: String, vm: RangeViewModel, modifier: Modifier) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Plate(modifier = modifier.testTag("range-axes-plate")) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Axes", style = type.titleMedium, color = colors.text)
            Text(
                "${state.runPastCount} of ${state.rows.size} run past",
                style = type.bodySmall, color = colors.text3,
                modifier = Modifier.testTag("range-run-past"),
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(TICK_COLUMN))
            TqTableHeaderCell("Axis", Modifier.weight(1f))
            TqTableHeaderCell("Maps", Modifier.width(NUMBER_COLUMN), numeric = true)
            TqTableHeaderCell("In $revision", Modifier.width(NUMBER_COLUMN), numeric = true)
            TqTableHeaderCell("Logged", Modifier.width(NUMBER_COLUMN), numeric = true)
            TqTableHeaderCell("New", Modifier.width(NUMBER_COLUMN), numeric = true)
        }
        state.rows.forEach { row ->
            TqTableRowDivider()
            AxisRow(row, selected = row.id == state.selected?.id, vm = vm)
        }
    }
}

@Composable
private fun AxisRow(row: RangeAxisRowUi, selected: Boolean, vm: RangeViewModel) {
    val colors = TqTheme.colors

    @Composable
    fun number(value: Double?, tag: String, warn: Boolean = false) = Text(
        value?.let { RangeText.number(it) }.orEmpty(),
        style = TqTheme.typography.monoNumbers,
        color = if (warn) colors.warn else colors.text,
        textAlign = androidx.compose.ui.text.style.TextAlign.End,
        modifier = Modifier.width(NUMBER_COLUMN).padding(horizontal = 8.dp).testTag("range-$tag-${row.id}"),
    )

    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp)
            .background(if (selected) colors.violetFill else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(TICK_COLUMN)) {
            if (row.tickable) {
                Checkbox(
                    checked = row.ticked,
                    onCheckedChange = { vm.setTicked(row.id, it) },
                    modifier = Modifier.testTag("range-tick-${row.id}")
                        .semantics { contentDescription = "Write ${row.label}" },
                )
            }
        }
        Column(Modifier.weight(1f)) {
            TqQuietLink(
                row.label,
                onClick = { vm.select(row.id) },
                modifier = Modifier.testTag("range-axis-${row.id}").semantics { this.selected = selected },
            )
            row.missingMapName?.let {
                Text(
                    "$it is not in this definition",
                    style = TqTheme.typography.bodySmall, color = colors.warn,
                    modifier = Modifier.testTag("range-missing-${row.id}"),
                )
            }
        }
        number(row.maps.takeIf { row.missingMapName == null }?.toDouble(), "maps")
        number(row.fileTop, "file-top")
        number(row.logged, "logged", warn = row.runsPast)
        number(row.newTop, "new")
    }
}

@Composable
private fun SelectedPlate(selected: RangeSelectionUi, vm: RangeViewModel, modifier: Modifier) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Plate(modifier = modifier.testTag("range-selected-plate")) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(selected.label, style = type.titleMedium, color = colors.text)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Top of the axis", style = type.bodyMedium, color = colors.text, modifier = Modifier.weight(1f))
                TqPillField(
                    value = selected.topText,
                    onValueChange = { vm.setTop(selected.id, it) },
                    modifier = Modifier.width(120.dp).testTag("range-top-field")
                        .semantics { contentDescription = "Top of the axis" },
                )
                Text(selected.unit, style = type.bodySmall, color = colors.text3, modifier = Modifier.padding(start = 8.dp))
            }
            Figure("Breakpoints", selected.breakpointCount, "range-breakpoint-count")
            Figure("Maps on it", selected.mapsOnIt, "range-maps-on-it")
            selected.change?.takeIf { change -> change.groups.any { it.points().isNotEmpty() } }?.let { change ->
                Column(Modifier.testTag("range-largest-change"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker("Largest change")
                    ChangeLines(change, "range-change")
                }
            }
        }
    }
}

@Composable
private fun Figure(label: String, value: Int, tag: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text, modifier = Modifier.weight(1f))
        Text(
            value.toString(), style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text,
            modifier = Modifier.testTag(tag),
        )
    }
}

/** A kind's lines: the change that counts first, then the largest one when it is another point. */
private fun RangeKindChange.points(): List<RangeChangePoint> = listOfNotNull(first, largest.takeIf { it != first })

/** `+0.75 Grad KW · KFZW · 180 % · 3000 rpm`: data only, in the warning colour above one storage step. */
private fun RangeKindChange.line(point: RangeChangePoint): String {
    val sign = if (point.delta > 0) "+" else "−"
    val amount = sign + RangeText.number(kotlin.math.abs(point.delta), 4)
    val shownUnit = unit.takeUnless { it.all { c -> c == '-' || c.isWhitespace() } }?.let { " $it" }.orEmpty()
    return "$amount$shownUnit · ${point.map} · ${RangeText.number(point.x)} % · ${RangeText.number(point.y, 0)} rpm"
}

@Composable
private fun ChangeLines(change: RangeAxisChange, tag: String) {
    val colors = TqTheme.colors
    var line = 0
    change.groups.forEach { group ->
        group.points().forEach { point ->
            Text(
                group.line(point),
                style = TqTheme.typography.bodySmall,
                color = if (point.isWarning) colors.warn else colors.text2,
                modifier = Modifier.testTag("$tag-${line++}"),
            )
        }
    }
}

@Composable
private fun BreakpointsPlate(selected: RangeSelectionUi, revision: String, vm: RangeViewModel) {
    val colors = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Kicker("Breakpoints · ${selected.unit}")
            selected.breakpoints.forEachIndexed { index, rows ->
                val suffix = if (index == 0) "" else "-$index"
                if (selected.breakpoints.size > 1) {
                    Text(rows.owner, style = TqTheme.typography.bodySmall, color = colors.text3)
                }
                BreakpointRow("In $revision") {
                    MapAxis(
                        data = arrayOf(rows.old.toTypedArray()),
                        editable = false,
                        testTagPrefix = "range-breakpoints-old$suffix",
                    )
                }
                BreakpointRow("Rescaled", keepsTabAfterClick = true) {
                    MapAxis(
                        data = arrayOf(rows.new.toTypedArray()),
                        editable = true,
                        onDataChanged = { vm.setBreakpoints(selected.id, rows.keys, it[0].toList()) },
                        testTagPrefix = "range-breakpoints-new$suffix",
                        ringed = { col -> rows.new.getOrNull(col) != rows.old.getOrNull(col) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BreakpointRow(label: String, keepsTabAfterClick: Boolean = false, axis: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3,
            modifier = Modifier.width(ROW_LABEL_COLUMN),
        )
        TabMovesOn(Modifier.weight(1f), keepsTabAfterClick) { axis() }
    }
}

/**
 * [MapAxis] and [MapTable] take every Tab to walk their cells, so focus that reaches one by keyboard would stay in it.
 * Here Tab moves on; with [keepsTabAfterClick], a table that was clicked keeps walking its cells.
 */
@Composable
private fun TabMovesOn(modifier: Modifier = Modifier, keepsTabAfterClick: Boolean = false, content: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    var clicked by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { if (!it.hasFocus) clicked = false }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) clicked = true
                    }
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.key != Key.Tab || (clicked && keepsTabAfterClick)) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) {
                    focus.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                }
                true
            },
    ) { content() }
}

@Composable
private fun PreviewPlate(selected: RangeSelectionUi) {
    val map = selected.preview ?: return
    val colors = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth().testTag("range-preview"), contentPadding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Kicker("${selected.previewTitle} on the new axis")
                Text("Ringed · past the old axis", style = TqTheme.typography.bodySmall, color = colors.text3)
            }
            TabMovesOn {
                MapTable(
                    map = map,
                    editable = false,
                    testTagPrefix = "range-preview-map",
                    decimals = 3,
                    ringed = { row, col ->
                        val pastX = selected.ringAboveX?.let { map.xAxis[col] > it } == true
                        val pastY = selected.ringAboveY?.let { map.yAxis[row] > it } == true
                        pastX || pastY
                    },
                )
            }
        }
    }
}
