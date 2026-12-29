package ui.components

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import domain.math.map.Map3d
import kotlinx.coroutines.*
import ui.screens.axisrescaler.MapClipboardParser
import ui.theme.MxtDimens
import ui.theme.TqColors
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale


/** Semantics marker set on [MapTable] cells whose `ringed(row, col)` predicate is true. */
internal val MapCellRingedKey = SemanticsPropertyKey<Boolean>("MapCellRinged")
internal val MapCellTypedKey = SemanticsPropertyKey<Boolean>("MapCellTyped")
internal val MapCellDashedKey = SemanticsPropertyKey<Boolean>("MapCellDashed")
// The axis-header row is a kicker-sized strip (design-system.md table header), a little shorter than a
// value row, so a table squeezed between two cards keeps more of its data rows.
private val HEADER_HEIGHT = 18.dp
private val HEADER_WIDTH = 54.dp
private val LABEL_WIDTH = 150.dp

// Preserve the sixteen complete rows the original viewport showed at the old row height.
private const val MAX_ROWS_IN_VIEW = 16
private val CellOutlineWidth = 1.5.dp
private val CellSeparatorWidth = 1.dp

internal fun mapTableHeight(rows: Int): Dp =
    HEADER_HEIGHT + MxtDimens.sizeCellH * rows.coerceAtMost(MAX_ROWS_IN_VIEW)
private fun upTo(decimals: Int) = DecimalFormat("#." + "#".repeat(decimals), DecimalFormatSymbols(Locale.ROOT))
private val formatter = upTo(2)

/** A value a table has none for (NaN) is a blank cell. */
private fun DecimalFormat.shown(value: Double): String = if (value.isNaN()) "" else format(value)

/**
 * Refreshed TracQi heatmap fill shared by [MapTable] and [MapAxis] (matching `FuelTrimGrid`):
 * subtle violet tint ramping from low to high values over the plate surface, readable in dark and light themes.
 */
internal fun tqHeatFill(value: Double, min: Double, max: Double, colors: TqColors): Color {
    val norm = if (max > min && value.isFinite()) {
        ((value - min) / (max - min)).coerceIn(0.0, 1.0)
    } else 0.0
    return blendColors(colors.plate2, lerp(colors.mapLo, colors.mapHi, norm.toFloat()))
}

/** Blend an overlay color on top of a base color using the overlay's alpha. */
internal fun blendColors(base: Color, overlay: Color): Color {
    val a = overlay.alpha
    return Color(
        red = base.red * (1 - a) + overlay.red * a,
        green = base.green * (1 - a) + overlay.green * a,
        blue = base.blue * (1 - a) + overlay.blue * a,
        alpha = 1f
    )
}

internal fun DrawScope.drawCellOutline(color: Color, insetBeyondBorder: Dp, dashed: Boolean = false) {
    val stroke = CellOutlineWidth.toPx()
    val inset = insetBeyondBorder.toPx() + stroke / 2f
    if (size.width <= inset * 2 || size.height <= inset * 2) return
    drawRect(
        color = color,
        topLeft = Offset(inset, inset),
        size = Size(size.width - inset * 2, size.height - inset * 2),
        style = Stroke(
            width = stroke,
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null,
        ),
    )
}

/** One cell the tuner typed or pasted, as [MapTable] reports it. */
data class MapCellCommit(val row: Int, val column: Int, val value: Double)

@Composable
fun MapTable(
    map: Map3d,
    modifier: Modifier = Modifier,
    editable: Boolean = true,
    onMapChanged: ((Map3d) -> Unit)? = null,
    cellColorProvider: ((rowIdx: Int, colIdx: Int) -> Color?)? = null,
    onCellSelected: ((rowIdx: Int, colIdx: Int) -> Unit)? = null,
    /**
     * Receives a map pasted together with its axes (leading tab + x row, then `y<TAB>z...` rows, as the
     * Axis Rescaler and TunerPro copy it). Returns why the map cannot be used, or null once it is applied.
     * Without a handler such a paste is refused: its x row would otherwise land in the first row of values.
     */
    onMapPasted: ((Map3d) -> String?)? = null,
    testTagPrefix: String = "map",
    /** The most decimals a value shows: factors near 1 differ in the third and fourth. */
    decimals: Int = 2,
    /** Marks cells a write would change with an inset 1.5 dp amber ring without shifting layout or selection border. */
    ringed: ((row: Int, col: Int) -> Boolean)? = null,
    /**
     * Names every cell the tuner typed or pasted, also one given the value it already held, which [onMapChanged]
     * cannot tell from an untouched cell. A cell opened and closed without typing is not named.
     */
    onCellsCommitted: ((List<MapCellCommit>) -> Unit)? = null,
    /** Identifies a value entered by hand on this calculated map. */
    typed: ((row: Int, col: Int) -> Boolean)? = null,
    /** Marks cells extended past an original axis. */
    dashed: ((row: Int, col: Int) -> Boolean)? = null,
    /** Names the rows instead of their y breakpoints, in a wider row header. */
    rowLabels: List<String>? = null,
    /** Names the columns instead of their x breakpoints. */
    columnLabels: List<String>? = null,
    /**
     * Follows the open cell, at each change of its text: what is typed and not entered, with the map as
     * [onMapChanged] would get it while the text is a number. Null when the text says what the cell holds, and when
     * the cell closes, however it closes. Nothing is edited by it, and with it text that says what the cell holds is
     * not entered either.
     */
    onTyping: ((UnenteredText<Map3d>?) -> Unit)? = null,
) {
    val rowHeaderWidth = if (rowLabels == null) HEADER_WIDTH else LABEL_WIDTH
    val valueFormatter = remember(decimals) { upTo(decimals) }
    val zAxis = map.zAxis
    if (zAxis.isEmpty() || zAxis[0].isEmpty()) return

    val rowCount = zAxis.size
    val colCount = zAxis[0].size

    val (minValue, maxValue) = remember(zAxis) {
        var mn = Double.POSITIVE_INFINITY
        var mx = Double.NEGATIVE_INFINITY
        for (row in zAxis) {
            for (v in row) {
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
        }
        mn to mx
    }
    val colors = TqTheme.colors
    val selectedRing = if (colors.isDark) Color.White else colors.text
    val dataStyle = TqTheme.typography.dataSmall
    val typedStyle = dataStyle.copy(fontWeight = FontWeight.Bold)
    val headerStyle = TqTheme.typography.monoNumbers.copy(fontSize = 11.sp)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val cells = remember(zAxis, valueFormatter) { zAxis.map { row -> row.map(valueFormatter::shown) } }
    val resolvedColumnLabels = remember(map.xAxis, columnLabels) { columnLabels ?: map.xAxis.map(formatter::shown) }
    val cellWidth = remember(cells, resolvedColumnLabels, measurer, dataStyle, typedStyle, headerStyle, density, typed) {
        val dataWidth = cells.withIndex().maxOf { (r, row) ->
            row.withIndex().maxOf { (c, value) ->
                val style = if (typed?.invoke(r, c) == true) typedStyle else dataStyle
                measurer.measure(value, style, maxLines = 1).size.width
            }
        }
        val headerWidth = resolvedColumnLabels.maxOfOrNull { measurer.measure(it, headerStyle, maxLines = 1).size.width } ?: 0
        val measuredWidth = with(density) { maxOf(dataWidth, headerWidth).toDp() }
        // The handoff pads a cell by space1 on each side. With less, long values run together and touch the ring.
        maxOf(MxtDimens.sizeCellW, measuredWidth + MxtDimens.space1 * 2)
    }

    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var debounceJob by remember { mutableStateOf<Job?>(null) }

    // Selection state
    var selectedRow by remember { mutableStateOf(-1) }
    var selectedCol by remember { mutableStateOf(-1) }
    var editingRow by remember { mutableStateOf(-1) }
    var editingCol by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }
    var didType by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }
    val tableFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    var markedByKeyboard by remember { mutableStateOf(false) }
    var clickedIn by remember { mutableStateOf(false) }

    fun selectCell(row: Int, col: Int) {
        selectedRow = row
        selectedCol = col
        onCellSelected?.invoke(row, col)
    }

    fun openEditor(row: Int, col: Int) {
        editingRow = row
        editingCol = col
        editText = valueFormatter.shown(zAxis[row][col])
        didType = false
    }

    LaunchedEffect(map) {
        debounceJob?.cancel()
        debounceJob = null
        validationError = null
        if (selectedRow !in 0 until rowCount || selectedCol !in 0 until colCount) {
            selectedRow = -1
            selectedCol = -1
        }
        editingRow = -1
        editingCol = -1
    }

    fun notifyChanged(newZAxis: Array<Array<Double>>, debounce: Boolean = false) {
        debounceJob?.cancel()
        if (debounce) {
            debounceJob = scope.launch {
                delay(100)
                onMapChanged?.invoke(Map3d(map.xAxis.clone(), map.yAxis.clone(), newZAxis))
            }
        } else {
            onMapChanged?.invoke(Map3d(map.xAxis.clone(), map.yAxis.clone(), newZAxis))
        }
    }

    /** [text] in the cell at [row], [col] as [onTyping] gets it. */
    fun unentered(text: String, row: Int, col: Int): UnenteredText<Map3d>? {
        val number = text.parseDecimalOrNull()?.takeIf { it.isFinite() }
        if (text == valueFormatter.shown(zAxis[row][col]) || number == zAxis[row][col]) return null
        return UnenteredText(number?.let {
            val typed = Array(rowCount) { r -> zAxis[r].copyOf() }
            typed[row][col] = number
            Map3d(map.xAxis, map.yAxis, typed)
        })
    }

    fun commitEdit() {
        val committedRow = editingRow
        val committedCol = editingCol
        if (committedRow < 0 || committedCol < 0) return
        if (didType && (onTyping == null || unentered(editText, committedRow, committedCol) != null)) {
            val newVal = editText.parseDecimalOrNull()
            if (newVal != null) {
                val newZAxis = Array(rowCount) { r -> Array(colCount) { c -> zAxis[r][c] } }
                newZAxis[committedRow][committedCol] = newVal
                validationError = null
                notifyChanged(newZAxis)
                onCellsCommitted?.invoke(listOf(MapCellCommit(committedRow, committedCol, newVal)))
            } else {
                validationError = "Map values must be finite numbers"
            }
        }
        editingRow = -1
        editingCol = -1
    }

    fun focusTable() {
        // Transferring focus from the editor briefly reports a loss of focus on the table.
        val wasClickedIn = clickedIn
        tableFocusRequester.requestFocus()
        if (hasFocus) clickedIn = wasClickedIn
    }

    fun handleTab(back: Boolean) {
        val editing = editingRow >= 0
        val index = selectedRow * colCount + selectedCol
        val walks = clickedIn && !back && index in 0 until rowCount * colCount - 1
        commitEdit()
        // Forward exit starts after the editor. Moving the focus to the table first would Tab back into it.
        if (editing && (walks || back)) focusTable()
        if (walks) {
            val next = index + 1
            selectCell(next / colCount, next % colCount)
        } else {
            focusManager.moveFocus(if (back) FocusDirection.Previous else FocusDirection.Next)
        }
    }

    fun handleKey(key: Key, shift: Boolean): Boolean {
        val editing = editingRow >= 0
        when (key) {
            Key.Tab -> handleTab(shift)
            Key.Enter, Key.NumPadEnter -> {
                if (editing) {
                    commitEdit()
                    focusTable()
                } else if (editable && selectedRow >= 0) {
                    openEditor(selectedRow, selectedCol)
                }
            }
            Key.Escape -> {
                if (!editing) return false
                editingRow = -1
                editingCol = -1
                focusTable()
            }
            else -> {
                if (editing || selectedRow < 0) return false
                when (key) {
                    Key.Spacebar -> if (editable) openEditor(selectedRow, selectedCol)
                    Key.DirectionLeft -> selectCell(selectedRow, (selectedCol - 1).coerceAtLeast(0))
                    Key.DirectionRight -> selectCell(selectedRow, (selectedCol + 1).coerceAtMost(colCount - 1))
                    Key.DirectionUp -> selectCell((selectedRow - 1).coerceAtLeast(0), selectedCol)
                    Key.DirectionDown -> selectCell((selectedRow + 1).coerceAtMost(rowCount - 1), selectedCol)
                    else -> return false
                }
                markedByKeyboard = true
            }
        }
        return true
    }

    fun handleCopy() {
        if (selectedRow < 0 || selectedCol < 0) return
        val sb = StringBuilder()
        sb.append(valueFormatter.shown(zAxis[selectedRow][selectedCol]))
        clipboardManager.setText(AnnotatedString(sb.toString()))
    }

    fun handlePaste() {
        if (!editable || selectedRow < 0 || selectedCol < 0) return
        val text = clipboardManager.getText()?.text ?: return
        // A first cell that is empty or not a number is the corner of a map with axes.
        if (text.lineSequence().first().substringBefore('\t').parseDecimalOrNull() == null) {
            val pasted = try {
                MapClipboardParser.parseTsvOrThrow(text)
            } catch (e: IllegalArgumentException) {
                validationError = e.message ?: "Clipboard does not contain a map"
                return
            }
            val handler = onMapPasted
            val refusal = if (handler == null) {
                "This table takes values only; copy the values without the axis row and column"
            } else {
                handler(pasted)
            }
            if (handler != null && refusal == null) {
                // The pasted map replaces the whole table: an open cell editor would otherwise
                // write its stale text back over it on commit, and a pending debounced
                // value paste would land on top of it.
                debounceJob?.cancel()
                editingRow = -1
                editingCol = -1
                editText = ""
                onCellsCommitted?.invoke(
                    pasted.zAxis.take(rowCount).flatMapIndexed { r, row ->
                        row.take(colCount).mapIndexed { c, value -> MapCellCommit(r, c, value) }
                    }
                )
            }
            validationError = refusal
            return
        }
        val newZAxis = Array(rowCount) { r -> Array(colCount) { c -> zAxis[r][c] } }
        val lines = text.trim().split("\n")
        val committed = mutableListOf<MapCellCommit>()
        for ((i, line) in lines.withIndex()) {
            val values = line.split("\t")
            for ((j, value) in values.withIndex()) {
                val r = selectedRow + i
                val c = selectedCol + j
                if (r < rowCount && c < colCount) {
                    val parsed = value.parseDecimalOrNull()
                    if (parsed == null) {
                        validationError = "Clipboard contains a non-numeric map value"
                        return
                    }
                    newZAxis[r][c] = parsed
                    committed += MapCellCommit(r, c, parsed)
                }
            }
        }
        editingRow = -1
        editingCol = -1
        editText = ""
        validationError = null
        notifyChanged(newZAxis, debounce = true)
        onCellsCommitted?.invoke(committed)
    }

    val horizontalScroll = rememberScrollState()
    val verticalScroll = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(mapTableHeight(rowCount))
            .testTag("$testTagPrefix-root")
            .focusRequester(tableFocusRequester)
            .onFocusChanged {
                hasFocus = it.hasFocus
                if (!it.hasFocus) clickedIn = false
                if (it.isFocused && selectedRow < 0) {
                    markedByKeyboard = true
                    selectCell(0, 0)
                }
            }
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    val meta = event.isMetaPressed || event.isCtrlPressed
                    when {
                        meta && event.key == Key.C -> { handleCopy(); true }
                        meta && event.key == Key.V -> { handlePaste(); true }
                        else -> handleKey(event.key, event.isShiftPressed)
                    }
                } else false
            }
    ) {
        // Column headers row
        Row {
            // Top-left corner spacer
            Box(modifier = Modifier.size(rowHeaderWidth, HEADER_HEIGHT))

            Row(modifier = Modifier.horizontalScroll(horizontalScroll)) {
                for (c in 0 until colCount) {
                    val headerValue = resolvedColumnLabels.getOrNull(c).orEmpty()
                    Box(
                        modifier = Modifier.size(cellWidth, HEADER_HEIGHT)
                            .testTag("$testTagPrefix-x-$c"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = headerValue,
                            style = headerStyle,
                            textAlign = TextAlign.Center,
                            color = colors.text3
                        )
                    }
                }
            }
        }

        // Data rows
        Row(modifier = Modifier.weight(1f)) {
            // Row headers
            Column(modifier = Modifier.verticalScroll(verticalScroll)) {
                for (r in 0 until rowCount) {
                    val headerValue = rowLabels?.getOrNull(r)
                        ?: if (r < map.yAxis.size) formatter.format(map.yAxis[r]) else ""
                    Box(
                        modifier = Modifier.size(rowHeaderWidth, MxtDimens.sizeCellH)
                            .testTag("$testTagPrefix-y-$r")
                            .padding(end = 6.dp),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = headerValue,
                            style = headerStyle,
                            textAlign = TextAlign.End,
                            color = colors.text3
                        )
                    }
                }
            }

            // Data cells
            Box(
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        // The two scroll modifiers share a node. Expose one action for both axes.
                        scrollBy { dx, dy ->
                            val horizontal = horizontalScroll.dispatchRawDelta(dx)
                            val vertical = verticalScroll.dispatchRawDelta(dy)
                            horizontal != 0f || vertical != 0f
                        }
                    }
                    .horizontalScroll(horizontalScroll)
                    .verticalScroll(verticalScroll)
            ) {
                Column {
                    for (r in 0 until rowCount) {
                        Row {
                            for (c in 0 until colCount) {
                                val value = zAxis[r][c]
                                val isEditing = editingRow == r && editingCol == c
                                val isSelected = selectedRow == r && selectedCol == c && (hasFocus || !markedByKeyboard)
                                val bringIntoView = remember { BringIntoViewRequester() }
                                LaunchedEffect(isSelected) { if (isSelected) bringIntoView.bringIntoView() }

                                val isTyped = typed?.invoke(r, c) == true
                                val isDashed = dashed?.invoke(r, c) == true
                                val isRinged = ringed?.invoke(r, c) == true
                                // Keep the amber hand-entered value readable, including over status tints.
                                val baseColor = tqHeatFill(if (isTyped) minValue else value, minValue, maxValue, colors)
                                val overlay = cellColorProvider?.invoke(r, c)
                                val bgColor = if (overlay != null) blendColors(baseColor, overlay) else baseColor
                                val valueColor = if (isTyped) colors.primaryText else colors.text
                                val valueStyle = if (isTyped) typedStyle else dataStyle

                                Box(
                                    modifier = Modifier
                                        .size(cellWidth, MxtDimens.sizeCellH)
                                        .bringIntoViewRequester(bringIntoView)
                                        .testTag("$testTagPrefix-cell-$r-$c")
                                        .semantics {
                                            selected = isSelected
                                            if (isRinged) set(MapCellRingedKey, true)
                                            if (isTyped) set(MapCellTypedKey, true)
                                            if (isDashed) set(MapCellDashedKey, true)
                                        }
                                        .drawBehind {
                                            drawRect(bgColor)
                                            val solidOutline = isTyped || (isRinged && !isSelected)
                                            val inset = if (isSelected) 2.dp else 1.dp
                                            if (solidOutline) drawCellOutline(colors.cellChanged, inset)
                                            if (isDashed) {
                                                val dashInset = if (solidOutline) inset + CellOutlineWidth + 1.dp else inset
                                                drawCellOutline(colors.cellChanged, dashInset, dashed = true)
                                            }
                                        }
                                        .border(CellSeparatorWidth, colors.bg)
                                        .then(
                                            if (isSelected) Modifier.border(2.dp, selectedRing) else Modifier
                                        )
                                        .focusProperties { canFocus = false }
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            clickedIn = true
                                            markedByKeyboard = false
                                            if (editable && selectedRow == r && selectedCol == c) {
                                                openEditor(r, c)
                                            } else {
                                                commitEdit()
                                                selectCell(r, c)
                                                focusTable()
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isEditing && editable) {
                                        val focusRequester = remember { FocusRequester() }
                                        var hadFocus by remember { mutableStateOf(false) }
                                        val typing by rememberUpdatedState(onTyping)
                                        DisposableEffect(Unit) { onDispose { typing?.invoke(null) } }
                                        BasicTextField(
                                            value = editText,
                                            onValueChange = {
                                                editText = it
                                                didType = true
                                                typing?.invoke(unentered(it, r, c))
                                            },
                                            singleLine = true,
                                            textStyle = dataStyle.copy(textAlign = TextAlign.Center, color = colors.text),
                                            cursorBrush = SolidColor(colors.text),
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(2.dp)
                                                .focusRequester(focusRequester)
                                                .onFocusChanged {
                                                    if (it.isFocused) hadFocus = true
                                                    else if (hadFocus) commitEdit()
                                                }
                                        )
                                        LaunchedEffect(Unit) { focusRequester.requestFocus() }
                                    } else {
                                        Text(
                                            text = cells[r][c],
                                            style = valueStyle,
                                            textAlign = TextAlign.Center,
                                            color = valueColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        validationError?.let { error ->
            Text(
                text = error,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("$testTagPrefix-error")
            )
        }
    }
}
