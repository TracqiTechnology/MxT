package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asSkiaPath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Expected values come from design-system.md ("Plate (card)": clip-path
 * polygon(14px 0, 100% 0, 100% calc(100% - 14px), calc(100% - 14px) 100%, 0 100%, 0 14px)),
 * not from the shape's own code.
 */
class ChamferShapeTest {

    private val ground = Color(0xFF808080)
    private val groundArgb = 0xFF808080.toInt()

    @Test
    fun `plate outline is the design's six-point polygon`() {
        val shape = ChamferShape(14.dp)
        val vertices = shape.vertices(Size(200f, 100f), Density(1f))
        assertEquals(
            listOf(
                Offset(14f, 0f), Offset(200f, 0f), Offset(200f, 86f),
                Offset(186f, 100f), Offset(0f, 100f), Offset(0f, 14f),
            ),
            vertices,
        )

        val outline = shape.createOutline(Size(200f, 100f), LayoutDirection.Ltr, Density(1f))
        assertTrue(outline is Outline.Generic, "a chamfer is a path, not a rounded rectangle")
        val path = (outline as Outline.Generic).path.asSkiaPath()
        // Cut corners (top-left, bottom-right) are outside, the square corners and the middle inside.
        assertFalse(path.contains(5f, 5f), "top-left is cut")
        assertFalse(path.contains(195f, 95f), "bottom-right is cut")
        assertTrue(path.contains(195f, 5f), "top-right stays square")
        assertTrue(path.contains(5f, 95f), "bottom-left stays square")
        assertTrue(path.contains(100f, 50f))
        assertTrue(path.contains(10f, 10f) && path.contains(190f, 90f), "just beyond the cut line is inside")
    }

    @Test
    fun `the cut scales with density`() {
        val vertices = ChamferShape(14.dp).vertices(Size(400f, 200f), Density(2f))
        assertEquals(Offset(28f, 0f), vertices.first())
        assertEquals(Offset(0f, 28f), vertices.last())
    }

    @Test
    fun `rendered plate is cut at top-left and bottom-right only`() {
        val frame = renderFrame(200, 100) {
            Box(Modifier.fillMaxSize().background(ground)) {
                Plate(modifier = Modifier.size(200.dp, 100.dp)) {}
            }
        }
        assertEquals(groundArgb, frame.argb(2, 2), "top-left corner is the ground")
        assertEquals(groundArgb, frame.argb(197, 97), "bottom-right corner is the ground")
        // Top-right and bottom-left carry the plate: dark violet-black, nowhere near the grey ground.
        for ((x, y) in listOf(197 to 2, 2 to 97)) {
            assertTrue(frame.red(x, y) < 40 && frame.blue(x, y) < 60, "($x,$y) is plate, was ${Integer.toHexString(frame.argb(x, y))}")
        }
        // Centre: vertical gradient plate-1 #0E0B18 to plate-2 #08060E, so about #0B0813 halfway down.
        assertNear(0x0B, frame.red(100, 50), 3)
        assertNear(0x08, frame.green(100, 50), 3)
        assertNear(0x13, frame.blue(100, 50), 3)
    }

    @Test
    fun `plate top is plate-1 and bottom is plate-2`() {
        val frame = renderFrame(200, 100) {
            Plate(modifier = Modifier.size(200.dp, 100.dp)) {}
        }
        assertNear(0x0E, frame.red(100, 6), 3)
        assertNear(0x18, frame.blue(100, 6), 4)
        assertNear(0x08, frame.red(100, 93), 3)
        assertNear(0x0E, frame.blue(100, 93), 4)
    }

    @Test
    fun `chip is chamfered 5 px at top-left and bottom-right`() {
        val frame = renderFrame(100, 24) {
            Box(Modifier.fillMaxSize().background(ground)) {
                TqChip(text = "Beta", kind = ChipKind.Warn, modifier = Modifier.width(100.dp))
            }
        }
        assertEquals(groundArgb, frame.argb(1, 1), "top-left is cut")
        assertEquals(groundArgb, frame.argb(98, 22), "bottom-right is cut")
        assertTrue(frame.argb(98, 1) != groundArgb, "top-right stays square")
        assertTrue(frame.argb(1, 22) != groundArgb, "bottom-left stays square")
    }

    private fun assertNear(expected: Int, actual: Int, tolerance: Int) {
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")
    }
}
