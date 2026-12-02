package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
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
 * A table that is given a map-paste handler receives a pasted map with its axes
 * (leading tab + x row, then `y<TAB>z...` rows) as a whole, and shows the reason
 * when the handler refuses it. The handler's own table values stay as they were.
 */
@OptIn(ExperimentalTestApi::class)
class MapTableMapPasteTest {

    private fun stock() = Map3d(
        arrayOf(10.0, 20.0, 30.0),
        arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0))
    )

    private fun ComposeUiTest.pasteInto(
        clipboardText: String,
        onMapPasted: (Map3d) -> String?,
        changes: MutableList<Map3d>
    ) {
        val clipboard = InMemoryClipboard().also { it.setText(AnnotatedString(clipboardText)) }
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                var shown by remember { mutableStateOf(stock()) }
                MapTable(
                    map = shown,
                    onMapChanged = { shown = it; changes += it },
                    onMapPasted = onMapPasted,
                    testTagPrefix = "t"
                )
            }
        }
        onNodeWithTag("t-cell-1-1").performClick() // not the corner: the paste must not depend on the selection
        waitForIdle()
        onNodeWithTag("t-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        mainClock.advanceTimeBy(300)
        waitForIdle()
    }

    @Test
    fun handlerReceivesTheParsedAxesAndValues() = runComposeUiTest {
        val received = mutableListOf<Map3d>()
        val changes = mutableListOf<Map3d>()
        pasteInto("\t11\t22\t33\n1100\t7\t8\t9\n2200\t10\t11\t12", { received += it; null }, changes)

        assertEquals(1, received.size, "the handler is called once")
        val map = received.single()
        assertEquals(listOf(11.0, 22.0, 33.0), map.xAxis.toList())
        assertEquals(listOf(1100.0, 2200.0), map.yAxis.toList())
        assertEquals(listOf(7.0, 8.0, 9.0), map.zAxis[0].toList())
        assertEquals(listOf(10.0, 11.0, 12.0), map.zAxis[1].toList())
        // A handled paste is not also a block of values.
        assertTrue(changes.isEmpty(), "got ${changes.size} value changes besides the handled map")
        onNodeWithTag("t-error").assertDoesNotExist()
    }

    @Test
    fun handlerRefusalIsShownAndValuesStay() = runComposeUiTest {
        val changes = mutableListOf<Map3d>()
        pasteInto("\t11\t22\n1100\t7\t8", { "Pasted map is 1×2 but this map is 2×3" }, changes)

        onNodeWithTag("t-cell-0-0").assertTextEquals("1")
        onNodeWithTag("t-cell-1-2").assertTextEquals("6")
        onNodeWithTag("t-error").assertTextContains("Pasted map is 1×2 but this map is 2×3")
        assertTrue(changes.isEmpty(), "a refused map must not change the table")
    }

    @Test
    fun clipboardThatIsNotAMapShowsTheParserMessage() = runComposeUiTest {
        val received = mutableListOf<Map3d>()
        val changes = mutableListOf<Map3d>()
        // Header row without numbers in the x positions: the map parser's own message.
        pasteInto("\tfoo\tbar\n1000\t1\t2", { received += it; null }, changes)

        assertTrue(received.isEmpty(), "unparseable text must not reach the handler")
        onNodeWithTag("t-cell-0-0").assertTextEquals("1")
        onNodeWithTag("t-error").assertTextContains("Invalid X-axis value", substring = true)
    }

    @Test
    fun acceptedMapReplacesACellThatIsBeingEdited() = runComposeUiTest {
        val clipboard = InMemoryClipboard()
        var shown by mutableStateOf(stock())
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MapTable(
                    map = shown,
                    onMapChanged = { shown = it },
                    onMapPasted = { shown = it; null },
                    testTagPrefix = "t"
                )
            }
        }
        // Select cell 0,0, click again to open its editor, type a value that is not committed yet.
        onNodeWithTag("t-cell-0-0").performClick()
        onNodeWithTag("t-cell-0-0").performClick()
        onNode(hasSetTextAction()).performTextReplacement("99")
        runOnIdle { clipboard.setText(AnnotatedString("\t11\t22\t33\n1100\t7\t8\t9\n2200\t10\t11\t12")) }
        onNodeWithTag("t-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        runOnIdle { assertEquals(7.0, shown.zAxis[0][0], "the handler took the pasted map") }

        // Leaving the old editor must not bring its text back over the pasted map.
        onNodeWithTag("t-root").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        mainClock.advanceTimeBy(300)
        waitForIdle()
        runOnIdle { assertEquals(7.0, shown.zAxis[0][0], "an open editor overwrote the pasted map") }
        onNodeWithTag("t-cell-0-0").assertTextEquals("7")
    }
}
