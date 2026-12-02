package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import domain.math.map.Map3d
import ui.screens.axisrescaler.InMemoryClipboard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A map copied from the Axis Rescaler (or TunerPro) carries its axes: a leading tab
 * and the x breakpoints, then one `y<TAB>z...` row per breakpoint. A table that only
 * holds values must not take that text as a block of values: the x row would land in
 * z row 0 and every later row would shift one column right, with no error.
 *
 * Both tests compile against the table without the map-paste parameter, so they run
 * against the old behaviour too.
 */
@OptIn(ExperimentalTestApi::class)
class MapTablePasteWithAxesTest {

    private fun stock() = Map3d(
        arrayOf(10.0, 20.0, 30.0),
        arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0))
    )

    /** Pastes [clipboardText] with the cell at 0,0 selected; returns every map the table reported. */
    private fun ComposeUiTest.pasteInto(clipboardText: String, changes: MutableList<Map3d>) {
        val clipboard = InMemoryClipboard().also { it.setText(AnnotatedString(clipboardText)) }
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                // The host applies what the table reports, as a screen does.
                var shown by remember { mutableStateOf(stock()) }
                MapTable(map = shown, onMapChanged = { shown = it; changes += it }, testTagPrefix = "t")
            }
        }
        onNodeWithTag("t-cell-0-0").performClick()
        waitForIdle()
        onNodeWithTag("t-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        mainClock.advanceTimeBy(300) // paste notifications are debounced by 100 ms
        waitForIdle()
    }

    @Test
    fun mapWithAxesIsRefusedAndValuesStayWhereTheyWere() = runComposeUiTest {
        val changes = mutableListOf<Map3d>()
        // What the Axis Rescaler's Copy button puts on the clipboard.
        pasteInto("\t10\t20\t30\n1000\t7\t8\t9\n2000\t10\t11\t12", changes)

        // Values first: a table that took the text as values would show 10 here (the x row).
        onNodeWithTag("t-cell-0-0").assertTextEquals("1")
        onNodeWithTag("t-cell-0-2").assertTextEquals("3")
        onNodeWithTag("t-cell-1-0").assertTextEquals("4")
        assertTrue(changes.isEmpty(), "a refused paste must not report a changed map, got ${changes.size}")
        onNodeWithTag("t-error").assertTextContains("axis", substring = true, ignoreCase = true)
    }

    @Test
    fun plainValueBlockStillPastesFromTheSelectedCell() = runComposeUiTest {
        val changes = mutableListOf<Map3d>()
        pasteInto("7\t8\n9\t10", changes)

        assertEquals(1, changes.size, "one paste, one change")
        val z = changes.single().zAxis
        // 2x2 block at row 0, col 0; the rest keeps its value.
        assertEquals(listOf(7.0, 8.0, 3.0), z[0].toList())
        assertEquals(listOf(9.0, 10.0, 6.0), z[1].toList())
        // The axes are the table's own.
        assertEquals(listOf(10.0, 20.0, 30.0), changes.single().xAxis.toList())
        assertEquals(listOf(1000.0, 2000.0), changes.single().yAxis.toList())
        onNodeWithTag("t-error").assertDoesNotExist()
    }
}
