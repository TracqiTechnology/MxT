package domain.model.plsol

import kotlin.test.*

/**
 * Tests for [Plsol] — VE model forward path (pressure → load conversion).
 */
class PlsolTest {

    @Test
    fun `plsol companion method produces sane pressure at low load`() {
        // At low load (idle), pressure should be below barometric (vacuum)
        val pssol = Plsol.plsol(
            pu = 1013.0,      // Sea level baro (hPa)
            ps = 500.0,       // Previous manifold estimate
            tans = 25.0,      // Intake temp (°C)
            tmot = 90.0,      // Coolant temp (°C)
            kfurl = 0.1037,   // RS3 2.5T VE factor
            rlsol = 30.0      // Low load (%)
        )

        assertTrue(pssol > 0.0, "Pressure should be positive")
        assertTrue(pssol < 1013.0, "At low load, pressure should be below baro (vacuum)")
    }

    @Test
    fun `plsol companion method produces sane pressure at high load`() {
        // At high load (WOT boost), pressure should be above barometric
        val pssol = Plsol.plsol(
            pu = 1013.0,
            ps = 1500.0,
            tans = 25.0,
            tmot = 90.0,
            kfurl = 0.1037,
            rlsol = 150.0     // High load (boost)
        )

        assertTrue(pssol > 1013.0, "At high load (boost), pressure should exceed baro")
    }

    @Test
    fun `plsol pressure increases with load`() {
        val pressureLow = Plsol.plsol(1013.0, 500.0, 25.0, 90.0, 0.1037, 30.0)
        val pressureMid = Plsol.plsol(1013.0, 800.0, 25.0, 90.0, 0.1037, 80.0)
        val pressureHigh = Plsol.plsol(1013.0, 1500.0, 25.0, 90.0, 0.1037, 150.0)

        assertTrue(pressureMid > pressureLow,
            "Mid load pressure ($pressureMid) should exceed low load ($pressureLow)")
        assertTrue(pressureHigh > pressureMid,
            "High load pressure ($pressureHigh) should exceed mid load ($pressureMid)")
    }

    @Test
    fun `plsol constructor generates points array`() {
        val plsol = Plsol(
            pu = 1013.0,
            tans = 25.0,
            kfurl = 0.1037
        )

        assertEquals(400, plsol.points.size, "Default constructor generates 400 points")
        // Pressure should generally increase with load
        // Check overall trend: last point > first point
        assertTrue(plsol.points.last().y > plsol.points.first().y,
            "Pressure at high load should exceed pressure at low load")
    }

    @Test
    fun `plsol with explicit load range`() {
        val loads = listOf(20.0, 40.0, 60.0, 80.0, 100.0, 120.0, 150.0, 180.0)
        val plsol = Plsol(
            pu = 1013.0,
            tans = 25.0,
            kfurl = 0.1037,
            load = loads
        )

        assertEquals(loads.size, plsol.points.size, "Should have one point per load value")

        // Verify monotonically increasing
        for (i in 1 until plsol.points.size) {
            assertTrue(plsol.points[i].y > plsol.points[i - 1].y,
                "Pressure at load ${loads[i]} (${plsol.points[i].y}) should exceed at ${loads[i - 1]} (${plsol.points[i - 1].y})")
        }
    }

    @Test
    fun `plsol with MED17 typical kfurl value`() {
        // MED17 RS3 profile uses kfurl=0.1037 (static approximation of runtime fupsrls_w)
        val pssol = Plsol.plsol(
            pu = 1013.0,
            ps = 1200.0,
            tans = 25.0,
            tmot = 90.0,
            kfurl = 0.1037,
            rlsol = 100.0  // 100% load
        )

        // 100% load with residual gas correction produces above-atmospheric pressure
        assertTrue(pssol > 0.0, "Pressure should be positive")
        assertTrue(pssol in 800.0..2000.0,
            "At 100% load, pssol ($pssol) should be in reasonable range")
    }

    // ── Funktionsrahmen values (added with the PLSOL FR fix) ─────────────
    //
    // ME7 FR (me7-internal me7/me7-raw.txt): l.54322 linear rl-ps relation with offset KFPIRG and slope KFPSURL;
    // l.130334-130337 pssol from (rlsol + rfagr) / fupsrl_w "durch Korrektur mit dem internen AGR-Partialdruck
    // pirg_w"; l.130343 plsol = pssol / vpsspls_w. rfagr = psagr_w / ps_w is the EXTERNAL EGR share: no supported
    // platform has external EGR (SY_AGR 0 in the ME7 1.8T, MED9 2.0 TFSI and MED17 RS3 A2Ls; the 8D0907551M
    // 2.7T DAMOS has no psagr), so rfagr = 0 and
    //
    //     plsol = (rlsol / fupsrl + pirg) / fpbrkds / vpsspls
    //
    // with pirg = KFPRG * pu / 1013 = 70 * pu / 1013, fpbrkds = 1.016, vpsspls = 1 (KFVPDKSD/E's ratio across the
    // throttle, with the throttle open: #299), fupsrl = kfurl * ftbr,
    // ftbr = 273 / (evtmod + 273) * (tans + 673.425) / 731.334, evtmod = tans + (tmot - tans) * 0.02.
    // Hand arithmetic at pu 1013, tans 20, tmot 96, kfurl 0.1037: evtmod 21.52; ftbr = 0.926993 * 0.948150 = 0.878884;
    // fupsrl = 0.091140.

    @Test
    fun `plsol follows the Funktionsrahmen at loads 50, 100 and 150`() {
        // (50 / 0.091140 + 70) / 1.016 = (548.605 + 70) / 1.016 = 608.863, and likewise 1148.828 and 1688.794
        val expected = mapOf(50.0 to 608.863, 100.0 to 1148.828, 150.0 to 1688.794)
        for ((load, hpa) in expected) {
            assertEquals(hpa, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, load), 0.001, "plsol at load $load")
        }
    }

    @Test
    fun `plsol does not depend on the previous manifold pressure without external EGR`() {
        // The FR's only ps term is rfagr = psagr / ps, and psagr is 0 (no external EGR).
        val reference = Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 100.0)
        for (ps in listOf(100.0, 400.0, 1500.0, 5000.0)) {
            assertEquals(reference, Plsol.plsol(1013.0, ps, 20.0, 96.0, 0.1037, 100.0), 1e-9, "ps $ps")
        }
    }

    @Test
    fun `plsol at zero load is the internal residual gas pressure divided by fpbrkds`() {
        // 70 / 1.016 = 68.898 at sea level; pirg scales with pu / 1013: 70 * 900 / 1013 = 62.192, / 1.016 = 61.212
        assertEquals(68.898, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 0.0), 0.001)
        assertEquals(61.212, Plsol.plsol(900.0, 900.0, 20.0, 96.0, 0.1037, 0.0), 0.001)
    }

    @Test
    fun `plsol takes the residual gas pressure and fpbrkds from the caller`() {
        // kfprg 100, fpbrkds 1.05 at load 100: (100 / 0.091140 + 100) / 1.05 = 1197.210 / 1.05 = 1140.20
        assertEquals(1140.20, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 100.0, kfprg = 100.0, fpbrkds = 1.05), 0.01)
    }

    @Test
    fun `the ME7 curve is the requested manifold pressure, without a fixed vpsspls (#299)`() {
        // vpsspls_w is KFVPDKSD/E's, and 1 with the throttle open under boost: pssol_w / plsol_w has a median of 1.0002 to
        // 1.0027 in the four public ME7 logs that have both. So the curve is pssol = (rlsol / fupsrl + pirg) / fpbrkds:
        // (548.606 + 70) / 1.016 = 608.864, (1097.213 + 70) / 1.016 = 1148.83, (1645.819 + 70) / 1.016 = 1688.80.
        val expected = mapOf(50.0 to 608.863, 100.0 to 1148.828, 150.0 to 1688.794)
        val curve = Plsol(pu = 1013.0, tans = 20.0, kfurl = 0.1037)
        val chosenLoads = Plsol(pu = 1013.0, tans = 20.0, kfurl = 0.1037, load = expected.keys.toList())
        for ((i, point) in expected.entries.withIndex()) {
            assertEquals(point.value, curve.points[point.key.toInt()].y, 0.002, "load ${point.key}")
            assertEquals(point.value, chosenLoads.points[i].y, 0.002, "chosen load ${point.key}")
        }
    }
}
