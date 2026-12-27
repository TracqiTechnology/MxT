package ui.components

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import ui.theme.MxTTheme
import ui.theme.TqDarkColors
import ui.theme.TqLightColors
import kotlin.test.Test
import kotlin.test.assertEquals

/** A breakpoint row rings only the columns it is told to; without being told, it draws no ring. */
@OptIn(ExperimentalTestApi::class)
class MapAxisRingTest {

    private fun ringedColumns(dark: Boolean, ringed: ((Int) -> Boolean)?): Pair<List<Int>, List<Int>> {
        var semantic = emptyList<Int>()
        var drawn = emptyList<Int>()
        val ring = (if (dark) TqDarkColors else TqLightColors).cellChanged
        runComposeUiTest {
            setContent {
                MxTTheme(darkTheme = dark) {
                    MapAxis(data = arrayOf(arrayOf(10.0, 20.0, 30.0)), editable = false, ringed = ringed)
                }
            }
            val cells = (0..2).map { onNodeWithTag("axis_cell_0_$it", useUnmergedTree = true) }
            semantic = (0..2).filter { cells[it].fetchSemanticsNode().config.getOrNull(MapCellRingedKey) == true }
            drawn = (0..2).filter { col ->
                val pixels = cells[col].captureToImage().toPixelMap()
                (0 until pixels.width).any { x -> (0 until pixels.height).any { y -> pixels[x, y] == ring } }
            }
        }
        return semantic to drawn
    }

    @Test
    fun `without ringed no cell is ringed`() {
        listOf(true, false).forEach { dark ->
            assertEquals(emptyList<Int>() to emptyList(), ringedColumns(dark, null), "dark=$dark")
        }
    }

    @Test
    fun `ringed columns alone are ringed`() {
        listOf(true, false).forEach { dark ->
            assertEquals(listOf(1) to listOf(1), ringedColumns(dark) { it == 1 }, "dark=$dark")
        }
    }
}
