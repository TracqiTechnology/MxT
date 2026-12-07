package ui.screens.ldrpid

import kotlin.test.Test
import kotlin.test.assertEquals

/** screens.md section 5: "Within ±50 (lime when ≥ 50 %, amber when < 20 %)". */
class WithinToneTest {
    @Test
    fun `lime from 50 percent, amber below 20 percent, plain between`() {
        assertEquals(WithinTone.GOOD, withinTone(50.0))
        assertEquals(WithinTone.GOOD, withinTone(71.4))
        assertEquals(WithinTone.MIXED, withinTone(49.99))
        assertEquals(WithinTone.MIXED, withinTone(40.0))
        assertEquals(WithinTone.MIXED, withinTone(20.0))
        assertEquals(WithinTone.POOR, withinTone(19.99))
        assertEquals(WithinTone.POOR, withinTone(0.0))
    }
}
