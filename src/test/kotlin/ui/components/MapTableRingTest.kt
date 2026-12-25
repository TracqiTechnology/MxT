package ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import domain.math.map.Map3d
import ui.theme.MxTTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapTableRingTest {

    private fun sampleMap(): Map3d = Map3d(
        xAxis = arrayOf(10.0, 20.0, 30.0),
        yAxis = arrayOf(1000.0, 2000.0),
        zAxis = arrayOf(
            arrayOf(0.0, 50.0, 100.0),
            arrayOf(100.0, 50.0, 0.0),
        ),
    )

    @Test
    fun `ringed cells draw inset amber ring in dark and light themes without altering tags or dimensions`() {
        for (dark in listOf(true, false)) {
            val expectedRing = if (dark) Color(0xFFF9B925) else Color(0xFFC98A00)
            runDesktopComposeUiTest(width = 300, height = 100) {
                setContent {
                    MxTTheme(darkTheme = dark) {
                        MapTable(
                            map = sampleMap(),
                            testTagPrefix = "ring",
                            ringed = { r, c -> (r == 0 && c == 0) || (r == 0 && c == 2) },
                        )
                    }
                }
                val ringedLow = onNodeWithTag("ring-cell-0-0").fetchSemanticsNode()
                val plainMid = onNodeWithTag("ring-cell-0-1").fetchSemanticsNode()
                val ringedHigh = onNodeWithTag("ring-cell-0-2").fetchSemanticsNode()

                assertEquals(true, ringedLow.config.getOrNull(MapCellRingedKey))
                assertNull(plainMid.config.getOrNull(MapCellRingedKey))
                assertEquals(true, ringedHigh.config.getOrNull(MapCellRingedKey))
                assertEquals(plainMid.size, ringedLow.size, "ring must not alter cell dimensions")

                val pixels = onRoot().captureToImage().toPixelMap()
                for (node in listOf(ringedLow, ringedHigh)) {
                    val b = node.boundsInRoot
                    val cx = ((b.left + b.right) / 2f).roundToInt()
                    val topEdgeY = (b.top + 1f).roundToInt()
                    val c = pixels[cx, topEdgeY]
                    assertTrue(
                        abs(c.red - expectedRing.red) < 0.15f &&
                            abs(c.green - expectedRing.green) < 0.15f &&
                            abs(c.blue - expectedRing.blue) < 0.15f,
                        "dark=$dark ringed cell top inset edge should be amber $expectedRing, got $c",
                    )
                }

                // Non-ringed cell top inset edge stays violet-tinted heatmap, never warm amber.
                val pb = plainMid.boundsInRoot
                val plainEdge = pixels[((pb.left + pb.right) / 2f).roundToInt(), (pb.top + 1f).roundToInt()]
                assertTrue(
                    plainEdge.blue >= plainEdge.red - 0.05f,
                    "dark=$dark non-ringed cell should not have amber ring, got $plainEdge",
                )
            }
        }
    }

    @Test
    fun `selected border takes precedence over changed-cell amber ring`() {
        // A selected cell looks the same with and without the ring: nothing amber shows past the border.
        fun selectedCell(ringed: ((Int, Int) -> Boolean)?): List<Int> {
            var pixels = emptyList<Int>()
            runDesktopComposeUiTest(width = 300, height = 100) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        MapTable(map = sampleMap(), testTagPrefix = "sel", ringed = ringed)
                    }
                }
                onNodeWithTag("sel-cell-0-0").performClick()
                waitForIdle()
                val image = onNodeWithTag("sel-cell-0-0").captureToImage().toPixelMap()
                val edge = image[image.width / 2, 1]
                assertTrue(edge.red > 0.85f && edge.green > 0.85f && edge.blue > 0.85f, "the cell is selected, got $edge")
                pixels = image.buffer.toList()
            }
            return pixels
        }
        assertEquals(selectedCell(ringed = null), selectedCell(ringed = { r, c -> r == 0 && c == 0 }))
    }
}
