package ui.screens.axisrescaler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import domain.math.AxisRescaler
import domain.math.EdgeMode
import domain.math.ResamplingMethod
import domain.math.map.Map3d
import domain.model.axisrescaler.PastAxis
import domain.model.axisrescaler.RESCALER_MAX_SIZE
import domain.model.axisrescaler.Rescaler
import domain.model.axisrescaler.RescalerAxis
import domain.model.axisrescaler.RescalerSource
import domain.model.axisrescaler.RescalerWrite
import domain.model.axisrescaler.rescalerCopyText
import domain.model.axisrescaler.tooLargeToRescale
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.LabelledCheckbox
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.UnenteredText
import ui.components.WriteBand
import ui.components.WriteBandAction
import ui.components.rememberWriteTarget
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqChip
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

private val formatter = DecimalFormat("#.##", DecimalFormatSymbols(Locale.ROOT))

/** Below this width the source and the new axes are stacked, however short their rows. */
private val SIDE_BY_SIDE_FROM = 800.dp

/** What a breakpoint takes in a [MapAxis] row, and what a [Plate] keeps free at each side. */
private val AXIS_CELL = 58.dp
private val PLATE_PADDING = 20.dp
private val PLATE_GAP = 16.dp

private val SIZE_FIELD_WIDTH = 104.dp

private const val LEAST_DECIMALS = 2
private const val MOST_DECIMALS = 4

/** The rescaler as it would be with the text in the open [cell], made [from] the one that is held. */
private class Typing(val cell: String, val from: Rescaler, val rescaler: Rescaler)

/** What the open [cell] or size field has typed and not entered, as an edit of the rescaler; null when nothing. */
private typealias TypingEdit = (cell: String, typed: UnenteredText<(Rescaler) -> Rescaler>?) -> Unit

private const val SOURCE_MAP = "axis-input-map"

/**
 * The Axis Rescaler. Without a [viewModel] it is the tool for a typed or pasted map, [preloadedMap] being one that
 * was pasted; with one it also takes the car's maps and writes them.
 *
 * [loadAxis] is the load axis Torque & Timing shows, where the car has it.
 */
@Composable
fun AxisRescalerScreen(
    preloadedMap: Map3d? = null,
    viewModel: AxisRescalerViewModel? = null,
    loadAxis: List<Double>? = null,
    onOpenTorqueTiming: (() -> Unit)? = {},
) {
    var local by remember(preloadedMap) {
        mutableStateOf(
            preloadedMap?.let { Rescaler().withSource(RescalerSource.Pasted(it)) } ?: Rescaler()
        )
    }
    val state = viewModel?.uiState?.collectAsState()?.value
    val rescaler = state?.rescaler ?: local
    var pasteRefusal by remember { mutableStateOf<String?>(null) }
    // What the last paste or copy did, for as long as nothing has changed since.
    var message by remember { mutableStateOf<Pair<Rescaler, String>?>(null) }
    var picking by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    // What is typed into an open cell is shown before it is entered. It is not the state, so nothing writes it.
    var typing by remember { mutableStateOf<Typing?>(null) }
    val open = typing?.takeIf { it.from == rescaler }
    val shown = open?.rescaler ?: rescaler

    /** What stands in [cell]'s own row or table: the one with the open cell is left as it is under the cursor. */
    fun around(cell: String): Rescaler = if (open?.cell == cell) rescaler else shown

    val type: TypingEdit = { cell, typed ->
        viewModel?.setUnentered(cell, typed != null)
        if (typed == null) {
            if (typing?.cell == cell) typing = null
        } else {
            // Text that makes no result yet leaves the last one up.
            typed.data?.let { change ->
                val next = change(rescaler)
                if (next.result().isSuccess) typing = Typing(cell, rescaler, next)
            }
        }
    }

    fun edit(change: (Rescaler) -> Rescaler) {
        pasteRefusal = null
        if (viewModel != null) viewModel.edit(change) else local = change(local)
    }

    fun paste(pasted: Map3d): String? {
        val refusal = tooLargeToRescale("Pasted map", pasted)
        if (refusal != null) {
            pasteRefusal = refusal
            return refusal
        }
        edit { it.withSource(RescalerSource.Pasted(pasted)) }
        val now = viewModel?.uiState?.value?.rescaler ?: local
        message = now to "Pasted ${pasted.yAxis.size}×${pasted.xAxis.size} source map"
        return null
    }

    fun pasteFromClipboard() {
        try {
            paste(MapClipboardParser.parseTsvOrThrow(requireNotNull(clipboard.getText()?.text) { "Clipboard is empty" }))
        } catch (e: IllegalArgumentException) {
            pasteRefusal = e.message
        }
    }

    val outcome = remember(shown) { shown.result() }
    val result = outcome.getOrNull()
    val source = rescaler.source
    val fromCar = source as? RescalerSource.FromCar
    val decimals = fromCar?.definition?.zAxis?.decimalPl?.coerceIn(LEAST_DECIMALS, MOST_DECIMALS) ?: LEAST_DECIMALS

    val content: @Composable ColumnScope.() -> Unit = {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            (state?.pickError ?: pasteRefusal ?: outcome.exceptionOrNull()?.message)?.let {
                Text(
                    text = it,
                    modifier = Modifier.testTag("axis-rescaler-error"),
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.bad,
                )
            }
            val summary = message?.takeIf { it.first == shown }?.second ?: result?.summary()
            summary?.let {
                Text(
                    text = it,
                    modifier = Modifier.testTag("axis-rescaler-status"),
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text2,
                )
            }

            val longestRow = with(rescaler) { listOf(source.map.xAxis.size, source.map.yAxis.size, xAxis.size, yAxis.size) }
            PlatePair(longestRow.max()) {
                SourcePlate(
                    rescaler = rescaler,
                    around = ::around,
                    type = type,
                    onPaste = ::pasteFromClipboard,
                    onFromCar = viewModel?.let { { picking = true } },
                    onEmpty = { edit { it.withSource(RescalerSource.empty()) } },
                    edit = ::edit,
                    modifier = Modifier,
                )
                NewAxesPlate(rescaler, ::around, loadAxis, ::edit, type, Modifier)
            }

            Plate(Modifier.fillMaxWidth()) {
                Kicker(fromCar?.definition?.tableName ?: "Source map")
                val inTable = around(SOURCE_MAP)
                MapTable(
                    map = inTable.source.map,
                    editable = fromCar == null,
                    onMapChanged = { map -> edit { it.withSourceMap(map) } },
                    onMapPasted = ::paste,
                    testTagPrefix = SOURCE_MAP,
                    decimals = decimals,
                    typed = inTable::isTyped,
                    onTyping = { open ->
                        type(SOURCE_MAP, open?.map { map -> { it: Rescaler -> it.withSourceMap(map) } })
                    },
                )
            }

            if (result != null) {
                ResultPlate(
                    title = (fromCar?.definition?.tableName ?: "Map") + " on the new axes",
                    rescaler = shown,
                    result = result,
                    decimals = decimals,
                    onCopy = {
                        clipboard.setText(AnnotatedString(rescalerCopyText(shown, result.rescaledMap)))
                        val map = result.rescaledMap
                        message = shown to
                            "Copied ${map.zAxis.size}×${map.zAxis.firstOrNull()?.size ?: 0} map to clipboard"
                    },
                )
            }
        }
    }

    if (viewModel != null && state != null && fromCar != null) {
        PageWithWriteBand(
            band = { RescalerBand(state, fromCar, viewModel, onOpenTorqueTiming) },
            content = content,
        )
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), content = content)
    }

    if (picking && viewModel != null && state != null) {
        MapPickerDialog(
            title = "Map from this car",
            tableDefinitions = state.carMaps,
            initialValue = fromCar?.definition,
            onSelected = {
                pasteRefusal = null
                viewModel.pick(it)
            },
            onDismiss = { picking = false },
            initialFilter = "",
        )
    }
}

/**
 * The source and the new axes: beside each other while the longest axis row, of [breakpoints] cells, shows whole in
 * half the width, else stacked. They are one composition either way, so a field being typed in stays when they move.
 */
@Composable
private fun PlatePair(breakpoints: Int, plates: @Composable () -> Unit) {
    Layout(plates, Modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = PLATE_GAP.roundToPx()
        val half = (constraints.maxWidth - gap) / 2
        val row = AXIS_CELL.roundToPx() * breakpoints + 2 * PLATE_PADDING.roundToPx()
        val beside = constraints.maxWidth >= SIDE_BY_SIDE_FROM.roundToPx() && row <= half
        val width = if (beside) half else constraints.maxWidth
        val placed = measurables.map { it.measure(Constraints.fixedWidth(width)) }
        val height = if (beside) placed.maxOf { it.height } else placed.sumOf { it.height } + gap * (placed.size - 1)
        layout(constraints.maxWidth, height) {
            var top = 0
            placed.forEachIndexed { index, plate ->
                if (beside) {
                    plate.placeRelative(index * (width + gap), 0)
                } else {
                    plate.placeRelative(0, top)
                    top += plate.height + gap
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourcePlate(
    rescaler: Rescaler,
    around: (String) -> Rescaler,
    type: TypingEdit,
    onPaste: () -> Unit,
    onFromCar: (() -> Unit)?,
    onEmpty: () -> Unit,
    edit: ((Rescaler) -> Rescaler) -> Unit,
    modifier: Modifier,
) {
    val map = rescaler.source.map
    val fromCar = rescaler.source is RescalerSource.FromCar
    val rows = map.zAxis.size
    val columns = map.zAxis.firstOrNull()?.size ?: 0
    Plate(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Kicker("Source")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TqOutlineButton("Paste map", onPaste, Modifier.testTag("axis-paste-map"), small = true)
                if (onFromCar != null) {
                    TqOutlineButton("Map from this car", onFromCar, Modifier.testTag("axis-car-map"), small = true)
                }
                if (rescaler.source != RescalerSource.empty()) {
                    TqOutlineButton("Empty map", onEmpty, Modifier.testTag("axis-empty-map"), small = true)
                }
            }
            if (fromCar) {
                Text(
                    text = "$rows × $columns",
                    modifier = Modifier.testTag("axis-input-size"),
                    style = TqTheme.typography.monoNumbers,
                    color = TqTheme.colors.text,
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (map.yAxis.isNotEmpty()) {
                        SizeField("Rows", rows, "axis-input-rows", type) { size ->
                            edit { it.withSourceSize(size, columns) }
                        }
                    }
                    if (map.xAxis.isNotEmpty()) {
                        SizeField("Columns", columns, "axis-input-cols", type) { size ->
                            edit { it.withSourceSize(rows, size) }
                        }
                    }
                }
            }
            val inX = around("axis-input-x").source.map.xAxis
            AxisRow("X axis", inX, "axis-input-x", editable = !fromCar, edit, type) { axis ->
                withSourceMap(Map3d(axis, source.map.yAxis, source.map.zAxis))
            }
            val inY = around("axis-input-y").source.map.yAxis
            AxisRow("Y axis", inY, "axis-input-y", editable = !fromCar, edit, type) { axis ->
                withSourceMap(Map3d(source.map.xAxis, axis, source.map.zAxis))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NewAxesPlate(
    rescaler: Rescaler,
    around: (String) -> Rescaler,
    loadAxis: List<Double>?,
    edit: ((Rescaler) -> Rescaler) -> Unit,
    type: TypingEdit,
    modifier: Modifier,
) {
    val x = rescaler.xAxis
    val y = rescaler.yAxis
    Plate(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Kicker("New axes")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (y.isNotEmpty()) {
                    SizeField("Rows", y.size, "axis-output-rows", type) { size ->
                        edit { it.withNewCount(RescalerAxis.Y, size) }
                    }
                }
                if (x.isNotEmpty()) {
                    SizeField("Columns", x.size, "axis-output-cols", type) { size ->
                        edit { it.withNewCount(RescalerAxis.X, size) }
                    }
                }
            }
            val inX = around("axis-output-x").xAxis.toTypedArray()
            AxisRow("X axis", inX, "axis-output-x", editable = true, edit, type) { axis ->
                withNewAxis(RescalerAxis.X, axis.toList())
            }
            val inY = around("axis-output-y").yAxis.toTypedArray()
            AxisRow("Y axis", inY, "axis-output-y", editable = true, edit, type) { axis ->
                withNewAxis(RescalerAxis.Y, axis.toList())
            }
            if (!loadAxis.isNullOrEmpty() && x.isNotEmpty()) {
                TqOutlineButton(
                    "Torque & Timing load axis",
                    { edit { it.withNewAxis(RescalerAxis.X, loadAxis) } },
                    Modifier.testTag("axis-torque-load"),
                    small = true,
                )
            }
            Kicker("Past the old axis")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TqSegmented(
                    options = PastAxis.entries,
                    selected = rescaler.past,
                    onSelect = { past -> edit { it.copy(past = past) } },
                    label = { if (it == PastAxis.HOLD) "Hold the last value" else "Follow the slope" },
                    optionTag = { if (it == PastAxis.HOLD) "axis-past-hold" else "axis-past-slope" },
                )
                if (rescaler.past == PastAxis.SLOPE) {
                    LabelledCheckbox(
                        label = "Cap to source min/max",
                        checked = rescaler.cap,
                        onChange = { cap -> edit { it.copy(cap = cap) } },
                        modifier = Modifier.testTag("axis-extrapolate-cap-checkbox"),
                    )
                }
            }
            Kicker("Between breakpoints")
            TqSegmented(
                options = ResamplingMethod.entries,
                selected = rescaler.method,
                onSelect = { method -> edit { it.copy(method = method) } },
                label = { if (it == ResamplingMethod.BILINEAR) "Bilinear" else "Monotone cubic" },
            )
        }
    }
}

/** A map of one axis has no row for the other. */
@Composable
private fun AxisRow(
    label: String,
    values: Array<Double>,
    tag: String,
    editable: Boolean,
    edit: ((Rescaler) -> Rescaler) -> Unit,
    type: TypingEdit,
    with: Rescaler.(Array<Double>) -> Rescaler,
) {
    fun axisOf(rows: Array<Array<Double>>) = rows.firstOrNull()?.takeIf { it.isNotEmpty() }
    if (values.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = TqTheme.typography.labelMedium, color = TqTheme.colors.text2)
        MapAxis(
            data = arrayOf(values),
            editable = editable,
            onDataChanged = { rows -> axisOf(rows)?.let { axis -> edit { it.with(axis) } } },
            testTagPrefix = tag,
            onTyping = { open ->
                type(tag, open?.map { rows -> axisOf(rows)?.let { axis -> { it: Rescaler -> it.with(axis) } } })
            },
        )
    }
}

/**
 * A number of breakpoints, taken as it is typed. What the tool cannot have changes nothing and counts as not entered,
 * and the field goes back to the real size when it is left, or at Escape or Enter.
 */
@Composable
private fun SizeField(label: String, size: Int, tag: String, type: TypingEdit, onSize: (Int) -> Unit) {
    var text by remember(size) { mutableStateOf(size.toString()) }
    val unentered = text.toIntOrNull() != size
    val report by rememberUpdatedState(type)
    DisposableEffect(unentered) {
        if (unentered) report(tag, UnenteredText(null))
        onDispose { report(tag, null) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = TqTheme.typography.labelMedium, color = TqTheme.colors.text2)
        TqPillField(
            value = text,
            onValueChange = { typed ->
                text = typed
                typed.toIntOrNull()?.takeIf { it in 1..RESCALER_MAX_SIZE }?.let(onSize)
            },
            modifier = Modifier
                .width(SIZE_FIELD_WIDTH)
                .onFocusChanged { if (!it.isFocused) text = size.toString() }
                .onPreviewKeyEvent { event ->
                    val ends = event.key == Key.Escape || event.key == Key.Enter || event.key == Key.NumPadEnter
                    val back = event.type == KeyEventType.KeyDown && ends && text != size.toString()
                    if (back) text = size.toString()
                    back
                }
                .testTag(tag),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultPlate(
    title: String,
    rescaler: Rescaler,
    result: AxisRescaler.RescaleResult,
    decimals: Int,
    onCopy: () -> Unit,
) {
    val colors = TqTheme.colors
    Plate(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Kicker(title)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                CellCount("Total", result.totalCells)
                CellCount("Exact", result.exactMatchCount)
                CellCount(
                    if (result.edgeMode == EdgeMode.CLAMP) "Clamped" else "Extrapolated",
                    result.extrapolatedCount,
                    if (result.extrapolatedCount > 0) ChipKind.Warn else ChipKind.Neutral,
                    Modifier.testTag("axis-edge-chip"),
                )
                TqOutlineButton("Copy", onCopy, Modifier.testTag("axis-copy-output"), small = true)
            }
            if (result.extrapolatedCount > 0) {
                Text(
                    text = edgeMessage(result, rescaler.source.map),
                    modifier = Modifier.testTag(
                        if (result.edgeMode == EdgeMode.CLAMP) "axis-clamp-message" else "axis-extrapolate-message"
                    ),
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
            if (result.droppedEdges.isNotEmpty()) {
                Text(
                    text = result.droppedEdges.joinToString("\n") { dropped ->
                        "The new ${dropped.axis} axis drops the source edge breakpoint " +
                            "${formatter.format(dropped.value)} — values inside the old range " +
                            "will shift when the ECU interpolates across it."
                    },
                    modifier = Modifier.testTag("axis-dropped-edge-warning"),
                    style = TqTheme.typography.bodySmall,
                    color = colors.bad,
                )
            }
            MapTable(
                map = result.rescaledMap,
                editable = false,
                testTagPrefix = "axis-output-map",
                decimals = decimals,
                dashed = { row, column -> result.extrapolatedCells[row][column] },
            )
        }
    }
}

@Composable
private fun CellCount(label: String, count: Int, kind: ChipKind = ChipKind.Neutral, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("$label:", style = TqTheme.typography.labelSmall, color = TqTheme.colors.text3)
        TqChip(count.toString(), kind)
    }
}

/** The write of a map of the car. With nothing to write the band offers the next thing to do with the draft. */
@Composable
private fun RescalerBand(
    state: AxisRescalerUiState,
    source: RescalerSource.FromCar,
    viewModel: AxisRescalerViewModel,
    onOpenTorqueTiming: (() -> Unit)?,
) {
    val target = rememberWriteTarget()
    val name = "${source.definition.tableName.substringBefore(" (").trim()} axes"
    // While the write for what is now typed is being worked out, the last one stays, switched off.
    val write = state.write
    val ready = write as? RescalerWrite.Ready
    WriteBand(
        title = ready?.let { "${it.title} axes" } ?: name,
        what = ready?.what ?: "axes and map",
        target = target,
        onWrite = { viewModel.write(target) },
        modifier = Modifier.testTag("axis-write-band"),
        enabled = state.currentWrite is RescalerWrite.Ready && !state.busy && !state.typedNotEntered,
        alwaysWrite = ready != null,
        idle = write == RescalerWrite.Nothing,
        // The draft is not finished on while something is typed, or a write may still come of it.
        pending = (write == null || write == RescalerWrite.Nothing) &&
            (state.typedNotEntered || state.currentWrite == null),
        reason = (write as? RescalerWrite.Refused)?.reason,
        status = when (val outcome = state.outcome) {
            null -> null
            BinWriteOutcome.Success -> BinWriteStatus.Success
            is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        },
        controls = {
            if (ready != null && ready.notes.isNotEmpty()) {
                Column {
                    ready.notes.forEach {
                        Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
                    }
                }
            }
        },
        action = if (write == RescalerWrite.OpenTorqueTiming && onOpenTorqueTiming != null) {
            WriteBandAction("Open Torque & Timing", onOpenTorqueTiming)
        } else {
            null
        },
    )
}

private fun AxisRescaler.RescaleResult.summary(): String {
    val edge = if (edgeMode == EdgeMode.CLAMP) "clamped" else "extrapolated"
    val between = when (method) {
        ResamplingMethod.BILINEAR -> "bilinear interpolation"
        ResamplingMethod.MONOTONE_CUBIC -> "monotone cubic interpolation"
    }
    return "Rescaled: $exactMatchCount exact, $extrapolatedCount $edge, $totalCells total cells using $between"
}

/** "X > 287.98, Y > 7000": only the sides of each source axis actually exceeded. */
private fun exceededBounds(source: Map3d, result: Map3d): String {
    val tolerance = 1e-9
    fun sides(name: String, from: Array<Double>, to: Array<Double>): List<String> {
        if (from.isEmpty() || to.isEmpty()) return emptyList()
        return listOfNotNull(
            "$name < ${formatter.format(from.first())}".takeIf { to.first() < from.first() - tolerance },
            "$name > ${formatter.format(from.last())}".takeIf { to.last() > from.last() + tolerance },
        )
    }
    return (sides("X", source.xAxis, result.xAxis) + sides("Y", source.yAxis, result.yAxis)).joinToString(", ")
}

/**
 * What filled the cells past the source's axes, from the inputs the result was worked out with. The CLAMP wording
 * is operator-approved verbatim with the real exceeded bounds substituted (bug #20).
 */
private fun edgeMessage(result: AxisRescaler.RescaleResult, source: Map3d): String {
    val bounds = exceededBounds(source, result.rescaledMap)
    val count = result.extrapolatedCount
    return when (result.edgeMode) {
        EdgeMode.CLAMP ->
            "$count cells lie beyond the source axis range ($bounds). They were filled with " +
                "the edge values, which is what the ECU already used there. They are not " +
                "calibrated values: review them before raising load or rpm."
        EdgeMode.LINEAR_BOUNDED -> {
            val min = source.zAxis.minOf { row -> row.min() }
            val max = source.zAxis.maxOf { row -> row.max() }
            "$count cells beyond the source axis range ($bounds) were extrapolated linearly " +
                "from the two outermost source breakpoints and bounded to the source map's " +
                "value range (${formatter.format(min)} to ${formatter.format(max)}). Uncheck " +
                "\"Cap to source min/max\" to continue stepping past the source range. They are " +
                "starting guesses, not calibrated values."
        }
        EdgeMode.LINEAR_UNBOUNDED ->
            "$count cells beyond the source axis range ($bounds) were extrapolated linearly " +
                "from the two outermost source breakpoints without capping to the source map's " +
                "value range. They are starting guesses, not calibrated values."
    }
}
