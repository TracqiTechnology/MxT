package ui.screens.ldrpid

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * screens.md section 5: "Within ±50 (lime when ≥ 50 %, amber when < 20 %)". The tone follows the percent the row
 * shows (a whole number), so a row never reads "50%" in plain or "20%" in amber.
 */
class WithinToneTest {
    @Test
    fun `lime from 50 percent, amber below 20 percent, plain between`() {
        assertEquals(WithinTone.GOOD, withinTone(50.0))
        assertEquals(WithinTone.GOOD, withinTone(71.4))
        assertEquals(WithinTone.MIXED, withinTone(49.4))
        assertEquals(WithinTone.MIXED, withinTone(40.0))
        assertEquals(WithinTone.MIXED, withinTone(20.0))
        assertEquals(WithinTone.POOR, withinTone(19.4))
        assertEquals(WithinTone.POOR, withinTone(0.0))
    }

    @Test
    fun `the tone is decided on the displayed whole percent`() {
        // 49.6 % shows "50%", which is lime; 19.6 % shows "20%", which is plain.
        assertEquals("50%", withinText(49.6))
        assertEquals(WithinTone.GOOD, withinTone(49.6))
        assertEquals("20%", withinText(19.6))
        assertEquals(WithinTone.MIXED, withinTone(19.6))
        // Just under each rounding step the text and the tone stay on the lower side.
        assertEquals("49%", withinText(49.4))
        assertEquals(WithinTone.MIXED, withinTone(49.4))
        assertEquals("19%", withinText(19.4))
        assertEquals(WithinTone.POOR, withinTone(19.4))
    }
}
