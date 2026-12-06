package domain.model.plsol

import kotlin.test.*

/**
 * Tests for [Plsol] with MED17 parameters, re-derived for the PLSOL FR fix.
 *
 * On MED17 the PLSOL screen's field holds the logged fupsrls_w itself (RS3 2.5T logs: about 0.091-0.1045). The MED17
 * Funktionsrahmen (MED17.1.62, BGLWM l.48508-48510) says "Auf fupsrl_w hat nur die Temperatur der Frischgasfüllung
 * Einfluss", and the string "ftbr" does not occur in it: the value already carries its temperature correction, so
 * the ME7 ftbr must not be applied to it again ([Plsol.plsol] with `fupsrlIsFinal = true`). The pressure then is the
 * ME7 FR relation (me7-raw.txt l.54322, l.130334-130343; no external EGR on any supported platform)
 *
 *     plsol = (rlsol / fupsrl + pirg) / fpbrkds / vpsspls,   pirg = 70 * pu / 1013, fpbrkds = vpsspls = 1.016.
 *
 * Hand arithmetic at pu 1013, fupsrl 0.091: load 20 -> (219.780 + 70) / 1.032256 = 280.725 hPa;
 * load 60 -> (659.341 + 70) / 1.032256 = 706.550; load 100 -> (1098.901 + 70) / 1.032256 = 1132.375;
 * load 180 -> (1978.022 + 70) / 1.032256 = 1984.025.
 */
class PlsolMed17Test {

    // ── MED17 constants ──────────────────────────────────────────────
    private val kfurlMed17 = 0.091          // fupsrls_w from RS3 2.5T logs
    private val kfurlMe7   = 0.1037         // traditional ME7 value
    private val pu         = 1013.0         // sea-level baro (hPa)
    private val tans       = 25.0           // intake air temp (°C)
    private val tmot       = 90.0           // coolant temp (°C, fully warm)

    private fun med17(pu: Double, tans: Double, fupsrl: Double, rlsol: Double) =
        Plsol.plsol(pu, pu, tans, tmot, fupsrl, rlsol, fupsrlIsFinal = true)

    // ── 0. The logged fupsrls_w is used as it is ────────────────────

    @Test
    fun `MED17 uses the logged fupsrl directly, ME7 scales the slope by ftbr`() {
        // fupsrl 0.1037 as typed: (100 / 0.1037 + 70) / 1.032256 = 1002.000 hPa
        assertEquals(1002.000, med17(1013.0, 20.0, 0.1037, 100.0), 0.001)
        // The ME7 path scales the same number by ftbr(20 degC, 96 degC) = 0.878884: 1130.737 hPa, 128.7 hPa higher.
        assertEquals(1130.737, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 100.0), 0.001)
    }

    @Test
    fun `MED17 pressure does not depend on the previous pressure`() {
        // Only external EGR (rfagr = psagr / ps, psagr = 0) depends on ps. (100 / 0.1045 + 70) / 1.032256 = 994.848 hPa.
        for (ps in listOf(100.0, 1013.0, 5000.0)) {
            assertEquals(994.848, Plsol.plsol(1013.0, ps, 20.0, 96.0, 0.1045, 100.0, fupsrlIsFinal = true), 0.001, "ps $ps")
        }
    }

    // ── 1. Idle ──────────────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at idle produces vacuum`() {
        val pssol = med17(pu, tans, kfurlMed17, 20.0)
        assertEquals(280.725, pssol, 0.001)
        assertTrue(pssol < pu, "At idle load, pressure ($pssol) should be below baro ($pu)")
    }

    // ── 2. Part throttle ────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at part throttle is below baro but above idle`() {
        val pssolIdle = med17(pu, tans, kfurlMed17, 20.0)
        val pssolPart = med17(pu, tans, kfurlMed17, 60.0)

        assertEquals(706.550, pssolPart, 0.001)
        assertTrue(pssolPart < pu,
            "At part throttle, pressure ($pssolPart) should still be below baro ($pu)")
        assertTrue(pssolPart > pssolIdle,
            "Part-throttle pressure ($pssolPart) should exceed idle ($pssolIdle)")
    }

    // ── 3. Full boost ───────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at full boost exceeds baro`() {
        val pssol = med17(pu, tans, kfurlMed17, 180.0)
        assertEquals(1984.025, pssol, 0.001)
        assertTrue(pssol > pu,
            "At 180% load, pressure ($pssol) should exceed baro ($pu)")
    }

    // ── 4. Monotonicity ─────────────────────────────────────────────

    @Test
    fun `MED17 pressure increases monotonically with load`() {
        val loads = listOf(20.0, 60.0, 100.0, 140.0, 180.0)
        val pressures = loads.map { rl -> med17(pu, tans, kfurlMed17, rl) }

        for (i in 1 until pressures.size) {
            assertTrue(pressures[i] > pressures[i - 1],
                "Pressure at load ${loads[i]} (${pressures[i]}) " +
                "should exceed load ${loads[i - 1]} (${pressures[i - 1]})")
        }
    }

    // ── 5. Constructor with explicit load range ─────────────────────

    @Test
    fun `MED17 constructor with explicit loads`() {
        val loads = listOf(20.0, 60.0, 100.0, 140.0, 180.0, 220.0)
        val plsol = Plsol(pu = pu, tans = tans, kfurl = kfurlMed17, load = loads, fupsrlIsFinal = true)

        assertEquals(loads.size, plsol.points.size,
            "Should produce one point per supplied load")
        assertEquals(280.725, plsol.points[0].y, 0.001)
        assertEquals(1132.375, plsol.points[2].y, 0.001)
        assertEquals(1984.025, plsol.points[4].y, 0.001)

        for (i in 1 until plsol.points.size) {
            assertTrue(plsol.points[i].y > plsol.points[i - 1].y,
                "Pressure at load ${loads[i]} (${plsol.points[i].y}) " +
                "should exceed load ${loads[i - 1]} (${plsol.points[i - 1].y})")
        }
    }

    @Test
    fun `MED17 constructor without loads is 400 points of the same relation`() {
        val plsol = Plsol(pu = 1013.0, tans = 20.0, kfurl = 0.1037, fupsrlIsFinal = true)
        assertEquals(400, plsol.points.size)
        // (50 / 0.1037 + 70) / 1.032256 = 534.906, (100 / 0.1037 + 70) / 1.032256 = 1002.000, load 150: 1469.093
        assertEquals(534.906, plsol.points[50].y, 0.001)
        assertEquals(1002.000, plsol.points[100].y, 0.001)
        assertEquals(1469.093, plsol.points[150].y, 0.001)
    }

    // ── 6. ME7 vs MED17 comparison ──────────────────────────────────

    @Test
    fun `lower kfurl produces higher pressure for same load`() {
        val rlsol = 100.0

        val pressureMe7   = med17(pu, tans, kfurlMe7,   rlsol)
        val pressureMed17 = med17(pu, tans, kfurlMed17, rlsol)

        // (100 / 0.1037 + 70) / 1.032256 = 1002.000 against (100 / 0.091 + 70) / 1.032256 = 1132.375
        assertEquals(1002.000, pressureMe7, 0.001)
        assertEquals(1132.375, pressureMed17, 0.001)
        assertTrue(pressureMed17 > pressureMe7,
            "MED17 pressure ($pressureMed17) should exceed ME7 ($pressureMe7) " +
            "at the same load because lower kfurl → lower VE conversion")
    }

    // ── 7. Altitude (Denver, pu≈850 hPa) ───────────────────────────

    @Test
    fun `MED17 at altitude shifts the full pressure curve`() {
        val puAltitude = 850.0
        val loads = listOf(20.0, 60.0, 100.0, 140.0, 180.0)

        val curveSea = Plsol(pu = pu,         tans = tans, kfurl = kfurlMed17, load = loads, fupsrlIsFinal = true)
        val curveAlt = Plsol(pu = puAltitude,  tans = tans, kfurl = kfurlMed17, load = loads, fupsrlIsFinal = true)

        // Only pirg scales with pu / 1013: 70 -> 70 * 850 / 1013 = 58.73 hPa, so the whole curve drops by
        // (70 - 58.73) / 1.032256 = 10.91 hPa.
        for (i in loads.indices) {
            assertEquals(10.912, curveSea.points[i].y - curveAlt.points[i].y, 0.001, "curve offset at load ${loads[i]}")
        }

        // Both curves should still be monotonically increasing
        for (curve in listOf(curveSea, curveAlt)) {
            for (i in 1 until curve.points.size) {
                assertTrue(curve.points[i].y > curve.points[i - 1].y,
                    "Pressure should increase with load")
            }
        }
    }

    // ── 8. Intake air temperature ──────────────────────────────────

    @Test
    fun `MED17 fupsrl is final, so the intake air temperature does not move the curve`() {
        // On the ME7 path a hot intake raises the pressure through ftbr; on MED17 the logged fupsrl_w already holds it.
        val cool = med17(pu, tans, kfurlMed17, 100.0)
        val hot = med17(pu, 45.0, kfurlMed17, 100.0)
        assertEquals(cool, hot, 1e-9)

        val me7Cool = Plsol.plsol(pu, pu, tans, tmot, kfurlMed17, 100.0)
        val me7Hot = Plsol.plsol(pu, pu, 45.0, tmot, kfurlMed17, 100.0)
        assertTrue(me7Hot > me7Cool, "ME7 path: hot intake ($me7Hot) should exceed cool ($me7Cool) through ftbr")
    }

    // ── 9. Crossover point (vacuum → boost) ─────────────────────────

    @Test
    fun `MED17 crossover from vacuum to boost occurs below 100 percent load`() {
        // pssol = pu where rl = (pu * 1.032256 - 70) * 0.091 = 88.79 % for kfurl = 0.091.
        val loads = (10..150).map { it.toDouble() }
        val crossoverLoad = loads.firstOrNull { med17(pu, tans, kfurlMed17, it) >= pu }

        assertNotNull(crossoverLoad,
            "Should find a load where pressure crosses baro")
        assertEquals(89.0, crossoverLoad, "first whole-percent load at or above 88.79 %")
    }
}
