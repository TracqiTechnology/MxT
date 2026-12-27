package ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import domain.math.map.Map3d
import ui.theme.MxTTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapTableTypedCellsTest {
    @Test
    fun `typed and dashed cells draw their own marks without hiding an existing ring or selection`() {
        for (dark in listOf(true, false)) {
            runDesktopComposeUiTest(width = 430, height = 180) {
                setContent {
                    MxTTheme(darkTheme = dark) {
                        MapTable(
                            map = Map3d(
                                arrayOf(1000.0, 2000.0, 3000.0),
                                arrayOf(60.0),
                                arrayOf(arrayOf(210.0, -9876543.21, 230.0)),
                            ),
                            typed = { _, col -> col == 1 },
                            dashed = { _, col -> col == 2 },
                            ringed = { _, col -> col == 1 },
                        )
                    }
                }
                val plain = onNodeWithTag("map-cell-0-0").fetchSemanticsNode()
                val typed = onNodeWithTag("map-cell-0-1")
                val dashed = onNodeWithTag("map-cell-0-2")
                assertNull(plain.config.getOrNull(MapCellTypedKey))
                assertEquals(true, typed.fetchSemanticsNode().config.getOrNull(MapCellRingedKey))
                assertEquals(true, typed.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
                assertEquals(true, dashed.fetchSemanticsNode().config.getOrNull(MapCellDashedKey))
                assertEquals(26, plain.size.height)
                assertTrue(plain.size.width >= 70, "the widest value sets the width for every column")
                assertEquals(plain.size, typed.fetchSemanticsNode().size)
                assertEquals(plain.size.width, onNodeWithTag("map-x-1").fetchSemanticsNode().size.width)

                val layouts = mutableListOf<TextLayoutResult>()
                onNode(hasText("-9876543.21") and hasAnyAncestor(hasTestTag("map-cell-0-1")), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val text = layouts.single()
                assertEquals(FontWeight.Bold, text.layoutInput.style.fontWeight)
                assertEquals(if (dark) Color(0xFFF9B925) else Color(0xFF7A5000), text.layoutInput.style.color)
                assertEquals(1, text.lineCount)
                assertEquals(11, text.getLineEnd(0, visibleEnd = true))
                assertTrue(text.multiParagraph.maxIntrinsicWidth <= text.size.width + 1f, "the value fits in its measured width")
                assertTrue(text.multiParagraph.height <= text.size.height + 1f, "the value fits in its measured height")

                val edge = if (dark) Color(0xFFF9B925) else Color(0xFFC98A00)
                fun resemblesEdge(color: Color) =
                    abs(color.red - edge.red) < 0.13f && abs(color.green - edge.green) < 0.13f &&
                        abs(color.blue - edge.blue) < 0.13f
                val typedPixels = typed.captureToImage().toPixelMap()
                assertTrue(resemblesEdge(typedPixels[typedPixels.width / 2, 1]))
                val dashPixels = dashed.captureToImage().toPixelMap()
                val line = (4 until dashPixels.width - 4).map { resemblesEdge(dashPixels[it, 1]) }
                assertTrue(line.any { it } && line.any { !it }, "a dashed edge has strokes and gaps")
                typed.performClick().assertIsSelected()
                val selected = typed.captureToImage().toPixelMap()
                assertTrue(resemblesEdge(selected[selected.width / 2, 2]))
                // The outermost pixel is the table separator. The next one is the selected border.
                assertEquals(if (dark) Color.White else Color(0xFF15121D), selected[selected.width / 2, 1])
            }
        }
    }
}
