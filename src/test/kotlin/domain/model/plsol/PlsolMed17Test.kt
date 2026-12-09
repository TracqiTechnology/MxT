package domain.model.plsol

import kotlin.test.*

/**
 * Tests for the MED17 curve of [Plsol], re-derived for #220.
 *
 * The MED17 Funktionsrahmen (MED17.1.62, me7-internal med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt)
 * computes the manifold setpoint in BGRLSOL, Bild PSRS (l.181930-181948): `psrs_w = rl2psrs(rlsol_w, rlrints_w,
 * fupsrls_w, pbrints_w)`. rlrints_w is 0 at lambda <= 1 (BGLWM l.48038), so at full load
 *
 *     psrs_w = rlsol_w / fupsrls_w + pbrints_w            (pbrints_w: BGLWM l.48352)
 *
 * fupsrls_w is the logged value itself (BGLWM l.48508-48510: only the fresh-gas temperature acts on it). There is no
 * fpbrkds, KFPRG, fho or vpsspls term (#220: the curve had applied ME7's pirg = 70 * fho, / 1.016, / 1.016).
 *
 * Hand arithmetic, fupsrls 0.1037, pbrints 40: load 50 -> 482.160 + 40 = 522.160; load 100 -> 964.320 + 40 = 1004.320;
 * load 150 -> 1446.480 + 40 = 1486.480. fupsrls 0.091, pbrints 0: load 20 -> 219.780; load 60 -> 659.341;
 * load 100 -> 1098.901; load 180 -> 1978.022.
 */
class PlsolMed17Test {

    private val kfurlMed17 = 0.091          // fupsrls_w from RS3 2.5T logs
    private val kfurlMe7   = 0.1037         // traditional ME7 value
    private val pu         = 1013.0         // sea-level baro (hPa)

    private fun psrs(fupsrl: Double, rlsol: Double, pbrints: Double = 0.0) = Plsol.psrs(rlsol, fupsrl, pbrints)

    // ── 0. The logged fupsrls_w and pbrints_w are used as they are ──

    @Test
    fun `psrs is rlsol over fupsrls plus pbrints (#220)`() {
        assertEquals(522.160, psrs(0.1037, 50.0, 40.0), 0.001)
        assertEquals(1004.320, psrs(0.1037, 100.0, 40.0), 0.001)
        assertEquals(1486.480, psrs(0.1037, 150.0, 40.0), 0.001)
        // The ME7 path is unchanged: 100 / (0.1037 * ftbr(20 degC, 96 degC) = 0.878884) -> 1130.737 hPa.
        assertEquals(1130.737, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 100.0), 0.001)
    }

    @Test
    fun `pbrints moves the whole curve by its own hPa and 0 leaves rlsol over fupsrls (#220)`() {
        // 100 / 0.1045 = 956.938 hPa with no pbrints_w logged; +25 with pbrints_w 25.
        assertEquals(956.938, psrs(0.1045, 100.0, 0.0), 0.001)
        assertEquals(981.938, psrs(0.1045, 100.0, 25.0), 0.001)
    }

    @Test
    fun `a zero fupsrls cannot be inverted and gives 0 not a huge pressure`() {
        assertEquals(0.0, psrs(0.0, 100.0, 40.0), 0.0)
    }

    // ── 1. Idle ──────────────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at idle produces vacuum`() {
        val psrs = psrs(kfurlMed17, 20.0)
        assertEquals(219.780, psrs, 0.001)
        assertTrue(psrs < pu, "At idle load, pressure ($psrs) should be below baro ($pu)")
    }

    // ── 2. Part throttle ────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at part throttle is below baro but above idle`() {
        val idle = psrs(kfurlMed17, 20.0)
        val part = psrs(kfurlMed17, 60.0)

        assertEquals(659.341, part, 0.001)
        assertTrue(part < pu, "At part throttle, pressure ($part) should still be below baro ($pu)")
        assertTrue(part > idle, "Part-throttle pressure ($part) should exceed idle ($idle)")
    }

    // ── 3. Full boost ───────────────────────────────────────────────

    @Test
    fun `MED17 kfurl 0_091 at full boost exceeds baro`() {
        val psrs = psrs(kfurlMed17, 180.0)
        assertEquals(1978.022, psrs, 0.001)
        assertTrue(psrs > pu, "At 180% load, pressure ($psrs) should exceed baro ($pu)")
    }

    // ── 4. Monotonicity ─────────────────────────────────────────────

    @Test
    fun `MED17 pressure increases monotonically with load`() {
        val loads = listOf(20.0, 60.0, 100.0, 140.0, 180.0)
        val pressures = loads.map { rl -> psrs(kfurlMed17, rl, 40.0) }

        for (i in 1 until pressures.size) {
            assertTrue(pressures[i] > pressures[i - 1],
                "Pressure at load ${loads[i]} (${pressures[i]}) should exceed load ${loads[i - 1]} (${pressures[i - 1]})")
        }
    }

    // ── 5. Curve with explicit load range ───────────────────────────

    @Test
    fun `MED17 curve with explicit loads`() {
        val loads = listOf(20.0, 60.0, 100.0, 140.0, 180.0, 220.0)
        val plsol = Plsol.med17(fupsrls = kfurlMed17, pbrints = 0.0, load = loads)

        assertEquals(loads.size, plsol.points.size, "Should produce one point per supplied load")
        assertEquals(219.780, plsol.points[0].y, 0.001)
        assertEquals(1098.901, plsol.points[2].y, 0.001)
        assertEquals(1978.022, plsol.points[4].y, 0.001)
        for (i in loads.indices) assertEquals(loads[i], plsol.points[i].x, 0.0)
    }

    @Test
    fun `MED17 curve without loads is 400 points of the same relation (#220)`() {
        val plsol = Plsol.med17(fupsrls = 0.1037, pbrints = 40.0)
        assertEquals(400, plsol.points.size)
        // The ME7 constants gave 534.906 / 1002.000 / 1469.093 here.
        assertEquals(522.160, plsol.points[50].y, 0.001)
        assertEquals(1004.320, plsol.points[100].y, 0.001)
        assertEquals(1486.480, plsol.points[150].y, 0.001)
    }

    // ── 6. A lower fupsrls gives a higher pressure for the same load ─

    @Test
    fun `lower fupsrls produces higher pressure for same load`() {
        val pressureMe7Value = psrs(kfurlMe7, 100.0)
        val pressureMed17 = psrs(kfurlMed17, 100.0)

        // 100 / 0.1037 = 964.320 against 100 / 0.091 = 1098.901
        assertEquals(964.320, pressureMe7Value, 0.001)
        assertEquals(1098.901, pressureMed17, 0.001)
        assertTrue(pressureMed17 > pressureMe7Value)
    }

    // ── 7. Crossover point (vacuum -> boost) ────────────────────────

    @Test
    fun `MED17 crossover from vacuum to boost occurs below 100 percent load`() {
        // psrs = pu where rl = 1013 * 0.091 = 92.18 % (pbrints 0).
        val loads = (10..150).map { it.toDouble() }
        val crossoverLoad = loads.firstOrNull { psrs(kfurlMed17, it) >= pu }

        assertNotNull(crossoverLoad, "Should find a load where pressure crosses baro")
        assertEquals(93.0, crossoverLoad, "first whole-percent load at or above 92.18 %")
    }
}
