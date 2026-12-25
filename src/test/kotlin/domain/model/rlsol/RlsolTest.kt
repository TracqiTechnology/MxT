package domain.model.rlsol

import domain.model.plsol.Plsol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Validates Rlsol.rlsol() produces physically sensible results for the
 * boost → load helper used in the DS1 scalar KFMIOP editor.
 */
class RlsolTest {

    @Test
    fun rlsolAtAtmosphericPressureGivesNearNaturallyAspiratedLoad() {
        // At 1013 mbar (atmospheric), load should be near 100% (naturally aspirated baseline)
        val load = Rlsol.rlsol(
            pu = 1013.0, ps = 1013.0,
            tans = 20.0, tmot = 90.0,
            kfurl = 0.106, plsol = 1013.0
        )
        assertTrue(load in 60.0..130.0, "At atmospheric pressure, load ≈ 75-100%, got $load")
    }

    @Test
    fun rlsolAtHighBoostGivesHighLoad() {
        // At 3500 mbar (~2.5 bar boost), load should be well above 300%
        val load = Rlsol.rlsol(
            pu = 1013.0, ps = 3500.0,
            tans = 20.0, tmot = 90.0,
            kfurl = 0.106, plsol = 3500.0
        )
        assertTrue(load > 300.0, "At 3500 mbar, load should be > 300%, got $load")
    }

    @Test
    fun rlsolIsMonotonicallyIncreasingWithPressure() {
        val pressures = listOf(1013.0, 1500.0, 2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 5000.0)
        val loads = pressures.map { p ->
            Rlsol.rlsol(1013.0, p, 20.0, 90.0, 0.106, p)
        }
        for (i in 1 until loads.size) {
            assertTrue(
                loads[i] > loads[i - 1],
                "Load should increase with pressure: ${pressures[i - 1]}→${loads[i - 1]}, ${pressures[i]}→${loads[i]}"
            )
        }
    }

    @Test
    fun rlsolAt5BarGivesApprox500PercentLoad() {
        // Customer feedback: "OTS goes to 400 but we can see 450-470 with 5 bar limit"
        val load = Rlsol.rlsol(
            pu = 1013.0, ps = 5000.0,
            tans = 20.0, tmot = 90.0,
            kfurl = 0.106, plsol = 5000.0
        )
        assertTrue(load in 400.0..600.0, "At 5 bar, load should be ~450-500%, got $load")
    }

    // ── Funktionsrahmen values (added with the PLSOL FR fix) ─────────────
    //
    // Inverse of the FR's plsol = (rlsol / fupsrl + pirg) / fpbrkds / vpsspls (me7-internal me7/me7-raw.txt l.54322,
    // l.130334-130337, l.130343; rfagr = 0, no external EGR on a supported platform):
    //
    //     rl = (plsol * vpsspls * fpbrkds - pirg) * fupsrl
    //
    // fpbrkds is 1.016 and vpsspls, KFVPDKSD/E's ratio across the throttle, is 1 with the throttle open (#299).
    // At pu 1013, tans 0, tmot 96, kfurl 0.106: evtmod = 0 + 96 * 0.02 = 1.92; ftbr = 273 / 274.92 * 673.425 / 731.334
    // = 0.993016 * 0.920818 = 0.914386; fupsrl = 0.106 * 0.914386 = 0.096925; pirg = 70.
    // 2100 mbar (pu 1013, pirg 70): (2100 * 1.016 - 70) * 0.096925 = (2133.6 - 70) * 0.096925 = 200.014 %.

    @Test
    fun `rlsol follows the Funktionsrahmen`() {
        val expected = mapOf(
            1013.0 to 92.971,   // (1013 * 1.016 - 70) * 0.096925
            2100.0 to 200.014,
            3000.0 to 288.643,
            3500.0 to 337.880,
            5200.0 to 505.289,
        )
        for ((pressure, load) in expected) {
            assertEquals(load, Rlsol.rlsol(1013.0, pressure, 0.0, 96.0, 0.106, pressure), 0.001, "rlsol at $pressure mbar")
        }
    }

    @Test
    fun `rlsol does not depend on the previous manifold pressure without external EGR`() {
        val reference = Rlsol.rlsol(1013.0, 2100.0, 0.0, 96.0, 0.106, 2100.0)
        for (ps in listOf(150.0, 1013.0, 5000.0)) {
            assertEquals(reference, Rlsol.rlsol(1013.0, ps, 0.0, 96.0, 0.106, 2100.0), 1e-9, "ps $ps")
        }
    }

    @Test
    fun `rlsol is negative below the internal residual gas pressure and zero at it`() {
        // plsol * 1.016 = 70 at plsol = 68.8976 hPa: the FR is linear, so it is not clamped at 0.
        assertEquals(0.0, Rlsol.rlsol(1013.0, 68.8976, 20.0, 96.0, 0.1037, 68.8976), 0.001)
        assertTrue(Rlsol.rlsol(1013.0, 30.0, 20.0, 96.0, 0.1037, 30.0) < 0.0)
    }

    @Test
    fun `rlsol inverts the Funktionsrahmen plsol`() {
        // plsol 1148.8285 hPa is the FR pressure for load 100 at 1013 / 20 / 96 / 0.1037 (PlsolTest).
        assertEquals(100.0, Rlsol.rlsol(1013.0, 1148.8285, 20.0, 96.0, 0.1037, 1148.8285), 0.001)
        for (load in listOf(0.0, 35.0, 100.0, 250.0)) {
            val pressure = Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, load)
            assertEquals(load, Rlsol.rlsol(1013.0, pressure, 20.0, 96.0, 0.1037, pressure), 1e-6, "round trip at load $load")
        }
    }
}
