package domain.model.closedloopfueling

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Hand-derived values for separating rka_w from the logged rk_w (validation.md).
 * Chain per ME7 FR me7-raw.txt 158173-158191:
 *   rk_pre = rk_w · lamsbg_w / (fr_w · fra_w) − rka_w
 *   factor = fr_w · fra_w · (rk_pre + rka_w) / rk_pre
 */
class Me7FuelChainTest {

    @Test
    fun `rk 15 rka 1_5 with neutral trims gives 10 over 9`() {
        // rk_pre = 15 − 1.5 = 13.5; factor = 15 / 13.5 = 10/9 (not (15 + 1.5)/15 = 1.1).
        assertEquals(10.0 / 9.0, Me7FuelChain.withAdditive(1.0, 1.0, 15.0, 1.5, 1.0)!!, 1e-12)
    }

    @Test
    fun `trims and lambda target enter the inversion`() {
        // Case 2 (validation.md): fr 0.9687, fra 1.1486, lamsbg 0.9746, rka 1.5, and the
        // rk_w the ECU logs for a pre-additive mass of 22: rk_w = 23.5 / 0.9746 · fr · fra.
        // Inversion returns rk_pre = 22, so factor = fr · fra · 23.5 / 22.
        val fr = 0.9687; val fra = 1.1486; val lamsbg = 0.9746
        val rk = 23.5 / lamsbg * fr * fra
        assertEquals(fr * fra * 23.5 / 22.0, Me7FuelChain.withAdditive(fr, fra, rk, 1.5, lamsbg)!!, 1e-12)
    }

    @Test
    fun `rka that cannot be separated returns null`() {
        assertNull(Me7FuelChain.withAdditive(1.0, 1.0, 15.0, 1.5, null), "lamsbg_w unknown")
        assertNull(Me7FuelChain.withAdditive(1.0, 1.0, 15.0, 1.5, 0.0), "lamsbg_w not positive")
        assertNull(Me7FuelChain.withAdditive(1.0, 1.0, 1.0, 1.5, 1.0), "rk_pre ≤ 0")
    }

    @Test
    fun `zero rka needs no lambda target and leaves the trims`() {
        assertEquals(1.02 * 1.05, Me7FuelChain.withAdditive(1.02, 1.05, 190.0, 0.0, null)!!, 1e-15)
    }
}
