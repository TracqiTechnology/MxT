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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

private val AXIS_CELL_WIDTH = 58.dp
private val AXIS_CELL_HEIGHT = 24.dp
private val axisFormatter = DecimalFormat("0.00", DecimalFormatSymbols(Locale.ROOT))

@Composable
fun MapAxis(
    data: Array<Array<Double>>,
    editable: Boolean = true,
    onDataChanged: ((Array<Array<Double>>) -> Unit)? = null,
    testTagPrefix: String = "axis",
    /** Breakpoints in these columns are ringed, as [MapTable] rings a cell. */
    ringed: ((col: Int) -> Boolean)? = null,
    /**
     * Follows the open cell, at each change of its text: what is typed and not entered, with the data as
     * [onDataChanged] would get it while the text makes a rising axis. Null when the text says what the cell holds,
     * and when the cell closes, however it closes. Nothing is edited by it, and with it text that says what the cell
     * holds is not entered either.
     */
    onTyping: ((UnenteredText<Array<Array<Double>>>?) -> Unit)? = null,
) {
    if (data.isEmpty() || data[0].isEmpty()) return

    val rowCount = data.size
    val colCount = data[0].size

    val (minValue, maxValue) = remember(data) {
        var mn = Double.POSITIVE_INFINITY
        var mx = Double.NEGATIVE_INFINITY
        for (row in data) {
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

    var selectedRow by remember { mutableStateOf(-1) }
    var selectedCol by remember { mutableStateOf(-1) }
    var editingRow by remember { mutableStateOf(-1) }
    var editingCol by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }
    var didType by remember { mutableStateOf(false) }
    var editSelectsAll by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }
    val axisFocusRequester = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    // A mark the keyboard made goes with the focus, so that only one row shows where the keyboard is.
    var markedByKeyboard by remember { mutableStateOf(false) }
    // A row that was clicked walks its cells with Tab; one the keyboard came to lets Tab go past it.
    var clickedIn by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    val dataContentKey = data.map { it.toList() }
    LaunchedEffect(dataContentKey) {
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

    fun validateAxis(newData: Array<Array<Double>>): String? {
        if (newData.any { row -> row.any { !it.isFinite() } }) {
            return "Axis values must be finite numbers"
        }
        if (newData.any { row -> row.indices.drop(1).any { row[it] <= row[it - 1] } }) {
            return "Axis values must be strictly increasing"
        }
        return null
    }

    fun notifyChanged(newData: Array<Array<Double>>, debounce: Boolean = false) {
        debounceJob?.cancel()
        if (debounce) {
            debounceJob = scope.launch {
                delay(100)
                onDataChanged?.invoke(newData)
            }
        } else {
            onDataChanged?.invoke(newData)
        }
    }

    /** [text] in the cell at [row], [col] as [onTyping] gets it. */
    fun unentered(text: String, row: Int, col: Int): UnenteredText<Array<Array<Double>>>? {
        val value = text.parseDecimalOrNull()
        if (text == axisFormatter.format(data[row][col]) || value == data[row][col]) return null
        val typed = value?.let { Array(rowCount) { r -> data[r].copyOf() }.apply { this[row][col] = value } }
        return UnenteredText(typed?.takeIf { validateAxis(it) == null })
    }

    fun commitEdit(advanceSelection: Boolean = false) {
        val committedRow = editingRow
        val committedCol = editingCol
        if (editingRow >= 0 && editingCol >= 0) {
            // The editor holds the value rounded to what the cell shows: left as it is, it is no edit.
            if (didType && (onTyping == null || unentered(editText, editingRow, editingCol) != null)) {
                val newVal = editText.parseDecimalOrNull()
                if (newVal == null) {
                    validationError = "Axis values must be finite numbers"
                } else {
                    val newData = Array(rowCount) { r -> Array(colCount) { c -> data[r][c] } }
                    newData[editingRow][editingCol] = newVal
                    validationError = validateAxis(newData)
                    if (validationError == null) notifyChanged(newData)
                }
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
        } else if (committedRow >= 0 && committedCol >= 0) {
            selectedRow = committedRow
            selectedCol = committedCol
        }
    }

    fun handlePaste() {
        if (!editable || selectedRow < 0 || selectedCol < 0) return
        val text = clipboardManager.getText()?.text ?: return
        val newData = Array(rowCount) { r -> Array(colCount) { c -> data[r][c] } }
        val values = text.trim().split("\t", "\n")
        for ((j, value) in values.withIndex()) {
            val c = selectedCol + j
            if (c < colCount) {
                val parsed = value.parseDecimalOrNull()
                if (parsed == null) {
                    validationError = "Clipboard contains a non-numeric axis value"
                    return
                }
                newData[selectedRow][c] = parsed
            }
        }
        validationError = validateAxis(newData)
        if (validationError == null) {
            editingRow = -1
            editingCol = -1
            editText = ""
            notifyChanged(newData, debounce = true)
        }
    }

    fun openEditor(row: Int, col: Int, selectAll: Boolean) {
        editingRow = row
        editingCol = col
        editText = axisFormatter.format(data[row][col])
        didType = false
        editSelectsAll = selectAll
    }

    /** Tab walks the cells of a clicked row up to the last one, and otherwise leaves. An open editor commits first. */
    fun handleTab(back: Boolean) {
        val editing = editingRow >= 0
        val walks = clickedIn && !back && selectedRow >= 0 &&
            selectedRow * colCount + selectedCol < rowCount * colCount - 1
        commitEdit(advanceSelection = walks)
        // Back from the editor starts at the row, or it would stop there on its way out.
        if (editing && (walks || back)) axisFocusRequester.requestFocus()
        if (!walks) focusManager.moveFocus(if (back) FocusDirection.Previous else FocusDirection.Next)
    }

    /** The keys of the row itself; false leaves the key to the open editor or to whatever is around. */
    fun handleKey(key: Key, shift: Boolean): Boolean {
        val editing = editingRow >= 0
        when (key) {
            Key.Tab -> handleTab(back = shift)
            Key.Enter, Key.NumPadEnter -> {
                if (!editing) {
                    if (editable && selectedRow >= 0) openEditor(selectedRow, selectedCol, selectAll = true)
                } else {
                    commitEdit()
                    // The editor goes with the commit; the keyboard stays on the row.
                    axisFocusRequester.requestFocus()
                }
            }
            Key.Escape -> {
                editingRow = -1
                editingCol = -1
                if (editing) axisFocusRequester.requestFocus()
            }
            else -> {
                if (editing || selectedRow < 0) return false
                markedByKeyboard = true
                when (key) {
                    Key.Spacebar -> if (editable) openEditor(selectedRow, selectedCol, selectAll = true)
                    Key.DirectionLeft -> selectedCol = (selectedCol - 1).coerceAtLeast(0)
                    Key.DirectionRight -> selectedCol = (selectedCol + 1).coerceAtMost(colCount - 1)
                    Key.DirectionUp -> selectedRow = (selectedRow - 1).coerceAtLeast(0)
                    Key.DirectionDown -> selectedRow = (selectedRow + 1).coerceAtMost(rowCount - 1)
                    else -> return false
                }
            }
        }
        return true
    }

    val horizontalScroll = rememberScrollState()

    Column {
        // The scrollbar overlays the row's bottom edge instead of adding height, so screens that fit their cards
        // to the axis row's height (KFZW at 1100 x 800, 1024 x 768) lay out as they did.
        Box {
        Row(
            modifier = Modifier
                .horizontalScroll(horizontalScroll)
                .testTag("${testTagPrefix}_root")
                .focusRequester(axisFocusRequester)
                // Focus that comes by keyboard needs a cell to stand on.
                .onFocusChanged {
                    hasFocus = it.hasFocus
                    if (!it.hasFocus) clickedIn = false
                    if (it.isFocused && selectedRow < 0) {
                        selectedRow = 0
                        selectedCol = 0
                        markedByKeyboard = true
                    }
                }
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown) {
                        val meta = event.isMetaPressed || event.isCtrlPressed
                        when {
                            meta && event.key == Key.C -> {
                                if (selectedRow >= 0 && selectedCol >= 0)
                                    clipboardManager.setText(AnnotatedString(axisFormatter.format(data[selectedRow][selectedCol])))
                                true
                            }
                            meta && event.key == Key.V -> { handlePaste(); true }
                            else -> handleKey(event.key, event.isShiftPressed)
                        }
                    } else false
                }
        ) {
            for (r in 0 until rowCount) {
                for (c in 0 until colCount) {
                val value = data[r][c]
                val isEditing = editingRow == r && editingCol == c
                val isSelected = selectedRow == r && selectedCol == c
                val isMarked = isSelected && (hasFocus || !markedByKeyboard)

                val bgColor = tqHeatFill(value, minValue, maxValue, colors)

                // #159: a row wider than its window scrolls; the selected cell (Tab, click) is brought fully into view.
                val bringIntoView = remember { BringIntoViewRequester() }
                LaunchedEffect(isSelected) { if (isSelected) bringIntoView.bringIntoView() }
                val isRinged = ringed?.invoke(c) == true

                Box(
                    modifier = Modifier
                        .size(AXIS_CELL_WIDTH, AXIS_CELL_HEIGHT)
                        .bringIntoViewRequester(bringIntoView)
                        .testTag("${testTagPrefix}_cell_${r}_${c}")
                        .semantics {
                            selected = isMarked
                            if (isRinged) set(MapCellRingedKey, true)
                        }
                        .drawBehind {
                            drawRect(bgColor)
                            if (isRinged && !isMarked) {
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
                        .then(if (isMarked) Modifier.border(2.dp, selectedRing) else Modifier)
                        .focusProperties { canFocus = false }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            clickedIn = true
                            if (editable && selectedRow == r && selectedCol == c) {
                                openEditor(r, c, selectAll = false)
                            } else {
                                commitEdit()
                                selectedRow = r
                                selectedCol = c
                                markedByKeyboard = false
                                axisFocusRequester.requestFocus()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isEditing && editable) {
                        val focusRequester = remember { FocusRequester() }
                        var hadFocus by remember { mutableStateOf(false) }
                        var field by remember {
                            val selection = if (editSelectsAll) TextRange(0, editText.length) else TextRange.Zero
                            mutableStateOf(TextFieldValue(editText, selection))
                        }
                        val typing by rememberUpdatedState(onTyping)
                        DisposableEffect(Unit) { onDispose { typing?.invoke(null) } }
                        BasicTextField(
                            value = field,
                            onValueChange = {
                                // Moving the cursor changes the field too, and types nothing.
                                val changed = it.text != field.text
                                field = it
                                editText = it.text
                                if (changed) {
                                    didType = true
                                    typing?.invoke(unentered(it.text, r, c))
                                }
                            },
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
                            text = axisFormatter.format(value),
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
        // #159: shown only when the row overflows, so the hidden breakpoints are visible and can be dragged to.
        if (horizontalScroll.canScrollForward || horizontalScroll.canScrollBackward) {
            HorizontalScrollbar(
                adapter = rememberScrollbarAdapter(horizontalScroll),
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().testTag("${testTagPrefix}_scrollbar"),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    hoverColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
        }
        validationError?.let { error ->
            Text(
                text = error,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("${testTagPrefix}_error")
            )
        }
    }
}
