package ui.screens.axisrescaler

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import domain.math.map.Map3d
import kotlin.test.Test

/** The result follows the text in an open cell, before Enter. The maps here are linear, so each value is hand arithmetic. */
@OptIn(ExperimentalTestApi::class)
class AxisRescalerLiveEditTest {

    private val pasted = Map3d(
        xAxis = arrayOf(10.0, 20.0, 30.0),
        yAxis = arrayOf(1000.0, 2000.0, 3000.0),
        zAxis = arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0), arrayOf(7.0, 8.0, 9.0)),
    )

    private fun ComposeUiTest.open(tag: String) {
        onNodeWithTag(tag).performClick()
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.editor() = onNode(hasSetTextAction() and isFocused())

    private fun ComposeUiTest.type(text: String) {
        editor().performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        editor().performKeyInput { pressKey(key) }
        mainClock.advanceTimeBy(200)
        waitForIdle()
    }

    private fun ComposeUiTest.shows(tag: String, text: String) = onNodeWithTag(tag).assertTextEquals(text)

    @Test
    fun `a new breakpoint recalculates the map while it is typed`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-output-x_cell_0_1")
        type("15")

        shows("axis-output-map-cell-0-1", "1.5")
        shows("axis-output-map-cell-2-1", "7.5")
        editor().assertTextEquals("15")
    }

    @Test
    fun `a source value recalculates the map while it is typed`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-input-map-cell-1-1")
        type("50")

        shows("axis-output-map-cell-1-1", "50")
        editor().assertTextEquals("50")
    }

    @Test
    fun `a source breakpoint moves the new axes and the map while it is typed`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-input-x_cell_0_2")
        type("40")

        shows("axis-output-x_cell_0_2", "40.00")
        editor().assertTextEquals("40")
    }

    @Test
    fun `text that is no breakpoint yet keeps the last result and shows no refusal`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-output-y_cell_0_1")
        type("1500")
        shows("axis-output-map-cell-1-0", "2.5")
        // "1" is under the 1000 before it, as on the way to "1600".
        type("1")

        shows("axis-output-map-cell-1-0", "2.5")
        onNodeWithTag("axis-output-y_error").assertDoesNotExist()
        editor().assertTextEquals("1")
    }

    @Test
    fun `Escape puts the result back`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-output-x_cell_0_1")
        type("15")
        shows("axis-output-map-cell-0-1", "1.5")
        press(Key.Escape)

        shows("axis-output-map-cell-0-1", "2")
        shows("axis-output-x_cell_0_1", "20.00")
    }

    @Test
    fun `Escape takes a typed source value out of the result and leaves the cell unmarked`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-input-map-cell-1-1")
        type("50")
        shows("axis-output-map-cell-1-1", "50")
        press(Key.Escape)

        shows("axis-output-map-cell-1-1", "5")
        shows("axis-input-map-cell-1-1", "5")
    }

    @Test
    fun `leaving a cell with text that is no breakpoint judges it then`() = runComposeUiTest {
        setContent { AxisRescalerScreen(preloadedMap = pasted) }

        open("axis-output-x_cell_0_1")
        type("15")
        type("5")
        press(Key.Enter)

        onNodeWithTag("axis-output-x_error").assertTextEquals("Axis values must be strictly increasing")
        shows("axis-output-map-cell-0-1", "2")
    }
}
