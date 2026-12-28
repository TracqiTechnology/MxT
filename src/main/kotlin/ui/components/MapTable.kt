package ui.components

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import domain.math.map.Map3d
import kotlinx.coroutines.*
import ui.screens.axisrescaler.MapClipboardParser
import ui.theme.TqColors
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

private val CELL_WIDTH = 58.dp
private val CELL_HEIGHT = 24.dp

/** Semantics marker set on [MapTable] cells whose `ringed(row, col)` predicate is true. */
internal val MapCellRingedKey = SemanticsPropertyKey<Boolean>("MapCellRinged")
// The axis-header row is a kicker-sized strip (design-system.md table header), a little shorter than a
// value row, so a table squeezed between two cards keeps more of its data rows.
private val HEADER_HEIGHT = 18.dp
private val HEADER_WIDTH = 54.dp
private val LABEL_WIDTH = 150.dp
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
    val maxAlpha = if (colors.isDark) 0.50 else 0.34
    val alpha = (0.05 + norm * maxAlpha).toFloat()
    return blendColors(colors.plate2, colors.violet.copy(alpha = alpha))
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
    /** Names the rows instead of their y breakpoints, in a wider row header. */
    rowLabels: List<String>? = null,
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

    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var debounceJob by remember { mutableStateOf<Job?>(null) }

    // Selection state
    var selectedRow by remember { mutableStateOf(-1) }
    var selectedCol by remember { mutableStateOf(-1) }
    var editingRow by remember { mutableStateOf(-1) }
    var editingCol by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }
    val tableFocusRequester = remember { FocusRequester() }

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

    fun commitEdit(advanceSelection: Boolean = false) {
        val committedRow = editingRow
        val committedCol = editingCol
        if (editingRow >= 0 && editingCol >= 0) {
            val newVal = editText.parseDecimalOrNull()
            if (newVal != null) {
                val newZAxis = Array(rowCount) { r -> Array(colCount) { c -> zAxis[r][c] } }
                newZAxis[editingRow][editingCol] = newVal
                validationError = null
                notifyChanged(newZAxis)
                if (typed) onCellsCommitted?.invoke(listOf(MapCellCommit(committedRow, committedCol, newVal)))
            } else {
                validationError = "Map values must be finite numbers"
            }
            editingRow = -1
            editingCol = -1
        }
        if (advanceSelection && selectedRow >= 0 && selectedCol >= 0) {
            val linearIndex = selectedRow * colCount + selectedCol + 1
            selectedRow = (linearIndex / colCount).coerceAtMost(rowCount - 1)
            selectedCol = if (linearIndex >= rowCount * colCount) {
                colCount - 1
            } else {
                linearIndex % colCount
            }
            onCellSelected?.invoke(selectedRow, selectedCol)
        } else if (committedRow >= 0 && committedCol >= 0) {
            selectedRow = committedRow
            selectedCol = committedCol
        }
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

    val tableHeight = minOf(HEADER_HEIGHT.value.toInt() + rowCount * CELL_HEIGHT.value.toInt(), 420).dp
    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(tableHeight)
            .testTag("$testTagPrefix-root")
            .focusRequester(tableFocusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    val meta = event.isMetaPressed || event.isCtrlPressed
                    when {
                        meta && event.key == Key.C -> { handleCopy(); true }
                        meta && event.key == Key.V -> { handlePaste(); true }
                        event.key == Key.Enter || event.key == Key.NumPadEnter -> { commitEdit(); true }
                        event.key == Key.Tab -> { commitEdit(advanceSelection = true); true }
                        event.key == Key.Escape -> { editingRow = -1; editingCol = -1; true }
                        else -> false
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
                    val headerValue = if (c < map.xAxis.size) formatter.format(map.xAxis[c]) else ""
                    Box(
                        modifier = Modifier.size(CELL_WIDTH, HEADER_HEIGHT)
                            .testTag("$testTagPrefix-x-$c"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = headerValue,
                            style = TqTheme.typography.monoNumbers,
                            fontSize = 11.sp,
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
                        modifier = Modifier.size(rowHeaderWidth, CELL_HEIGHT)
                            .testTag("$testTagPrefix-y-$r")
                            .padding(end = 6.dp),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = headerValue,
                            style = TqTheme.typography.monoNumbers,
                            fontSize = 11.sp,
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
                    .horizontalScroll(horizontalScroll)
                    .verticalScroll(verticalScroll)
            ) {
                Column {
                    for (r in 0 until rowCount) {
                        Row {
                            for (c in 0 until colCount) {
                                val value = zAxis[r][c]
                                val isEditing = editingRow == r && editingCol == c
                                val isSelected = selectedRow == r && selectedCol == c

                                val baseColor = tqHeatFill(value, minValue, maxValue, colors)
                                val overlay = cellColorProvider?.invoke(r, c)
                                val bgColor = if (overlay != null) blendColors(baseColor, overlay) else baseColor
                                val isRinged = ringed?.invoke(r, c) == true

                                Box(
                                    modifier = Modifier
                                        .size(CELL_WIDTH, CELL_HEIGHT)
                                        .testTag("$testTagPrefix-cell-$r-$c")
                                        .semantics { if (isRinged) set(MapCellRingedKey, true) }
                                        .drawBehind {
                                            drawRect(bgColor)
                                            if (isRinged && !isSelected) {
                                                val borderPx = 1.dp.toPx()
                                                val strokePx = 1.5.dp.toPx()
                                                val inset = borderPx + strokePx / 2f
                                                drawRect(
                                                    color = colors.cellChanged,
                                                    topLeft = Offset(inset, inset),
                                                    size = Size(size.width - inset * 2f, size.height - inset * 2f),
                                                    style = Stroke(width = strokePx),
                                                )
                                            }
                                        }
                                        .border(1.dp, colors.bg)
                                        .then(
                                            if (isSelected) Modifier.border(2.dp, selectedRing) else Modifier
                                        )
                                        .focusProperties { canFocus = false }
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            if (editable && selectedRow == r && selectedCol == c) {
                                                editingRow = r
                                                editingCol = c
                                                editText = valueFormatter.shown(value)
                                                typed = false
                                            } else {
                                                commitEdit()
                                                selectedRow = r
                                                selectedCol = c
                                                onCellSelected?.invoke(r, c)
                                                tableFocusRequester.requestFocus()
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (isEditing && editable) {
                                        val focusRequester = remember { FocusRequester() }
                                        var hadFocus by remember { mutableStateOf(false) }
                                        BasicTextField(
                                            value = editText,
                                            onValueChange = { editText = it; typed = true },
                                            singleLine = true,
                                            textStyle = TqTheme.typography.monoNumbers.copy(
                                                fontSize = 11.sp,
                                                textAlign = TextAlign.Center,
                                                color = colors.text
                                            ),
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
                                            text = valueFormatter.shown(value),
                                            style = TqTheme.typography.monoNumbers,
                                            fontSize = 11.sp,
                                            textAlign = TextAlign.Center,
                                            color = colors.text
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
