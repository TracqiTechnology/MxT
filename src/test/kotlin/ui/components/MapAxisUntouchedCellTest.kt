package ui.components

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** An axis cell shows two decimals: opening one and leaving it must not write those back over the value it holds. */
@OptIn(ExperimentalTestApi::class)
class MapAxisUntouchedCellTest {

    @Test
    fun `a cell opened and left without typing edits nothing`() = runComposeUiTest {
        val reported = mutableListOf<List<Double>>()
        setContent {
            MapAxis(
                data = arrayOf(arrayOf(5.0, 10.125, 20.0)),
                editable = true,
                onDataChanged = { reported += it[0].toList() },
            )
        }

        onNodeWithTag("axis_cell_0_1").performClick()
        onNodeWithTag("axis_cell_0_1").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        mainClock.advanceTimeBy(200)
        waitForIdle()

        assertEquals(emptyList(), reported)
    }
}
