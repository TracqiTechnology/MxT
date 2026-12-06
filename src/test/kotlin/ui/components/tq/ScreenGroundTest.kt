package ui.components.tq

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** design-system.md: tq-bg #09090B, 32 px grid of tq-grid (white at 1.8 %), violet glow (#5B12C9 at 20 %) top-right. */
class ScreenGroundTest {

    private val frame by lazy {
        renderFrame(1500, 1100) { ScreenGround(Modifier.fillMaxSize()) {} }
    }

    @Test
    fun `plain ground is tq-bg`() {
        // Far from the glow (bottom-left, 1000 px below the top-right corner) and off the grid lines.
        assertNear(0x09, frame.red(16, 1000), 1)
        assertNear(0x09, frame.green(16, 1000), 1)
        assertNear(0x0B, frame.blue(16, 1000), 1)
    }

    @Test
    fun `a grid line sits every 32 px and is a touch lighter than the ground`() {
        val onLine = frame.red(32, 1000)
        val off = frame.red(16, 1000)
        // white at 1.8 % over #09 lifts the red channel by 0.018 * (255 - 9), about 4
        assertNear(off + 4, onLine, 1)
        assertTrue(frame.red(64, 1000) == onLine, "the next line is 32 px further")
        assertTrue(frame.red(33, 1000) == off, "the line is 1 px wide")
        // the horizontal lines too
        assertNear(off + 4, frame.red(16, 960), 1)
    }

    @Test
    fun `violet glow is in the top-right corner`() {
        val topRight = frame.argb(1490, 10)
        val bottomLeft = frame.argb(10, 1090)
        fun violetness(argb: Int) = ((argb shr 16) and 0xFF) + (argb and 0xFF) - 2 * ((argb shr 8) and 0xFF)
        assertTrue(
            violetness(topRight) > violetness(bottomLeft) + 15,
            "top-right ${Integer.toHexString(topRight)} should be more violet than bottom-left ${Integer.toHexString(bottomLeft)}",
        )
    }

    private fun assertNear(expected: Int, actual: Int, tolerance: Int) {
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected ± $tolerance, was $actual")
    }
}
