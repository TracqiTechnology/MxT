package ui.components.tq

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UppercaseLabelTest {
    @Test
    fun `a lambda sign keeps its case in an uppercase label`() {
        assertEquals("LEAN OF TARGET · +0.106 λ", inUppercase("Lean of target · +0.106 λ"))
        assertEquals("OVERSHOOT · 993 MBAR · −15 °C", inUppercase("Overshoot · 993 mbar · −15 °C"))
    }
}
