package ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * #159: a row of 16 cells (16 x 58 dp) in a 400 dp box overflows. Tab onto a cell past the edge must scroll it
 * into view, and the overflow shows a scrollbar that reaches the last cell with the mouse.
 */
@OptIn(ExperimentalTestApi::class)
class MapAxisOverflowTest {

    private val values = Array(1) { Array(16) { (it + 1) * 100.0 } }

    private fun ComposeUiTest.lastCellWhole(): Boolean {
        val node = onNodeWithTag("axis_cell_0_15").fetchSemanticsNode()
        val host = onNodeWithTag("host").fetchSemanticsNode().boundsInRoot
        val shown = node.boundsInRoot
        return shown.width >= node.size.width - 0.5f && shown.left >= host.left && shown.right <= host.right
    }

    @Test
    fun `Tab to the last cell of an overflowing axis scrolls it into view`() = runComposeUiTest {
        setContent { Box(Modifier.width(400.dp).testTag("host")) { MapAxis(data = values) } }
        assertTrue(!lastCellWhole(), "premise: the 16th cell starts past the 400 dp edge")
        onNodeWithTag("axis_cell_0_0").performClick()
        waitForIdle()
        repeat(15) {
            onNodeWithTag("axis_root").performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
        }
        assertTrue(lastCellWhole(), "the selected last cell must be fully visible")
    }

    @Test
    fun `dragging the scrollbar of an overflowing axis reaches the last cell`() = runComposeUiTest {
        setContent { Box(Modifier.width(400.dp).testTag("host")) { MapAxis(data = values) } }
        onNodeWithTag("axis_scrollbar").performMouseInput {
            moveTo(Offset(4f, center.y))
            press()
            moveTo(Offset(width - 1f, center.y))
            release()
        }
        waitForIdle()
        assertTrue(lastCellWhole(), "the last cell must be fully visible after dragging to the end")
    }

    @Test
    fun `an axis that fits shows no scrollbar`() = runComposeUiTest {
        setContent { Box(Modifier.width(400.dp)) { MapAxis(data = arrayOf(arrayOf(1.0, 2.0, 3.0))) } }
        assertTrue(onAllNodes(hasTestTag("axis_scrollbar")).fetchSemanticsNodes().isEmpty())
    }
}
