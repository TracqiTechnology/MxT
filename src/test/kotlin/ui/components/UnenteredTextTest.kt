package ui.components

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What an open cell reports while its text is not what the cell holds. */
@OptIn(ExperimentalTestApi::class)
class UnenteredTextTest {

    private fun ComposeUiTest.open(tag: String) {
        onNodeWithTag(tag).performClick()
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.type(text: String) {
        onNode(hasSetTextAction()).performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onNode(hasSetTextAction()).performKeyInput { pressKey(key) }
        mainClock.advanceTimeBy(200)
        waitForIdle()
    }

    private val map = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0), arrayOf(arrayOf(1.0, 2.004)))

    @Test
    fun `a table cell reports text it cannot use, and nothing once it closes`() = runComposeUiTest {
        var reported: UnenteredText<Map3d>? = null
        setContent { MapTable(map = map, onTyping = { reported = it }) }
        open("map-cell-0-0")

        for (text in listOf("", "-", "9x")) {
            type(text)
            assertNotNull(reported, text)
            assertNull(reported?.data, text)
        }
        type("7")
        assertEquals(7.0, reported?.data?.zAxis?.get(0)?.get(0))
        type("1")
        assertNull(reported)
        type("9x")
        press(Key.Escape)
        assertNull(reported)
    }

    @Test
    fun `a table cell put back to what it shows keeps the value it holds`() = runComposeUiTest {
        val changed = mutableListOf<Map3d>()
        setContent { MapTable(map = map, onMapChanged = { changed += it }, onTyping = {}) }
        open("map-cell-0-1")

        type("3")
        type("2")
        press(Key.Enter)

        assertEquals(emptyList(), changed)
    }

    @Test
    fun `an axis cell reports text it cannot use, and nothing once it closes`() = runComposeUiTest {
        var reported: UnenteredText<Array<Array<Double>>>? = null
        setContent { MapAxis(data = arrayOf(arrayOf(5.0, 10.0, 20.0)), onTyping = { reported = it }) }
        open("axis_cell_0_1")

        for (text in listOf("", "25", "1", "1x")) {
            type(text)
            assertNotNull(reported, text)
            assertNull(reported?.data, text)
        }
        type("15")
        assertEquals(listOf(5.0, 15.0, 20.0), reported?.data?.get(0)?.toList())
        type("10")
        assertNull(reported)
        type("25")
        press(Key.Enter)
        assertNull(reported)
    }

    @Test
    fun `an axis cell put back to what it shows keeps the value it holds`() = runComposeUiTest {
        val changed = mutableListOf<List<Double>>()
        setContent {
            MapAxis(data = arrayOf(arrayOf(5.0, 10.004, 20.0)), onDataChanged = { changed += it[0].toList() }, onTyping = {})
        }
        open("axis_cell_0_1")

        type("15")
        type("10.00")
        press(Key.Enter)

        assertEquals(emptyList(), changed)
    }
}
