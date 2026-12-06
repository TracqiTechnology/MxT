package ui.screens.kfmiop

import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.rlsol.Rlsol
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Bug #14: a pressure entered on the KFMIOP screen must round-trip through the
 * load conversion and back to the same displayed pressure (typed equals shown,
 * within display rounding of 1 mbar).
 *
 * This test replicates the exact production pipeline of the KFMIOP screen's 2D
 * (ME7) mode:
 *  - KfmiopScreen.kt:131-132 converts the entered pressures to loads with
 *    `Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, p, 0.0, 96.0, 0.106, p)`.
 *  - `Kfmiop.calculateKfmiop` converts loads back to pressure with
 *    `Plsol.plsol(1013.0, 1013.0, 0.0, 96.0, 0.106, load)` when building
 *    `outputBoost` (Kfmiop.kt:48).
 *  - The screen displays the target boost from the peaks of `outputBoost`
 *    (boostChartData, KfmiopScreen.kt:184-202), converting PSI gauge to mbar
 *    absolute via `BoostUnit.MBAR`: `psi / 0.0145038 + 1013.0`
 *    (KfmiopScreen.kt:47).
 *
 * The reported failure (beta tester, Dec): entering 5200 mbar shows ~5186 mbar,
 * because the forward (rlsol) and reverse (plsol) conversions are run under
 * different conditions (pu 1030 vs 1013, ps = entered pressure vs 1013), so the
 * reverse is not the inverse of the forward.
 */
class KfmiopPressureRoundTripTest {

    /**
     * Realistic ME7 KFMIOP in algorithm convention (x = load %, y = RPM,
     * z = optimal torque %). Torque peaks at the highest load column, as in a
     * stock map, so the peak of outputBoost corresponds exactly to the entered
     * max boost pressure's load.
     */
    private fun me7KfmiopMap(): Map3d = Map3d(
        arrayOf(10.0, 30.0, 60.0, 90.0, 120.0, 150.0, 190.0),
        arrayOf(1000.0, 2000.0, 3000.0, 4000.0, 5000.0, 6000.0),
        arrayOf(
            arrayOf(4.0, 12.0, 26.0, 40.0, 54.0, 67.0, 85.0),
            arrayOf(5.0, 15.0, 31.0, 47.0, 63.0, 78.0, 97.0),
            arrayOf(5.0, 16.0, 32.0, 48.0, 64.0, 80.0, 100.0),
            arrayOf(5.0, 16.0, 32.0, 48.0, 64.0, 80.0, 100.0),
            arrayOf(5.0, 15.0, 31.0, 47.0, 62.0, 78.0, 98.0),
            arrayOf(4.0, 14.0, 29.0, 44.0, 59.0, 73.0, 92.0)
        )
    )

    /**
     * A map rescaled for a 3000 mbar sensor and 2500 mbar boost, analyzed again: 100 % torque sits at
     * rl(3000) (the sensor's limit) and the load axis ends at rl(2500) (the pressure limit).
     */
    @Test
    fun `a map rescaled for 3000 sensor and 2500 boost analyzes as 3000 and 2500`() {
        fun rl(mbar: Double) = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, mbar, 0.0, 96.0, 0.106, mbar)
        val rescaled = assertNotNull(Kfmiop.calculateKfmiop(me7KfmiopMap(), rl(3000.0), rl(2500.0))).outputKfmiop

        val analyzed = assertNotNull(Kfmiop.calculateKfmiop(rescaled, rl(3000.0), rl(2500.0)))

        assertEquals(3000.0, analyzed.maxMapSensorPressure, 1.0, "analyzed MAP sensor max")
        assertEquals(2500.0, analyzed.maxBoostPressure, 1.0, "analyzed boost max")
    }

    /**
     * The screen's pressure-to-load conversion at the app's ambient 1030 mbar against the Funktionsrahmen, by hand
     * (re-derived for the PLSOL FR fix; me7-raw.txt l.54322, l.130334-130343, no external EGR):
     * rl = (p * 1.016 * 1.016 - 70 * 1030 / 1013) * 0.106 * ftbr, ftbr(tans 0, tmot 96) = 0.914386, pirg = 71.1747.
     * 3000 mbar: (3096.768 - 71.175) * 0.096925 = 293.256 %.
     */
    @Test
    fun `the screen's pressure-to-load conversion follows the Funktionsrahmen`() {
        val expected = mapOf(2500.0 to 243.230, 3000.0 to 293.256, 5200.0 to 513.369)
        for ((mbar, load) in expected) {
            assertEquals(load, Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, mbar, 0.0, 96.0, 0.106, mbar), 0.001, "rl at $mbar mbar")
        }
    }

    @Test
    fun `entered 5200 mbar round-trips to 5200 mbar displayed target boost`() {
        val enteredMbar = 5200.0

        // Exactly what KfmiopScreen computes from the entered values.
        val maxMapSensorLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, enteredMbar, 0.0, 96.0, 0.106, enteredMbar)
        val maxBoostPressureLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, enteredMbar, 0.0, 96.0, 0.106, enteredMbar)

        val result = Kfmiop.calculateKfmiop(me7KfmiopMap(), maxMapSensorLoad, maxBoostPressureLoad)
        assertNotNull(result, "calculateKfmiop returned null for a valid map")

        // Displayed target peak boost: max of outputBoost (PSI gauge), shown in
        // mbar absolute via BoostUnit.MBAR (KfmiopScreen.kt:47).
        val peakPsi = result.outputBoost.zAxis.maxOf { row -> row.max() }
        val displayedMbarAbs = peakPsi / 0.0145038 + 1013.0

        assertTrue(
            abs(displayedMbarAbs - enteredMbar) <= 1.0,
            "Entered $enteredMbar mbar but derived/displayed max boost is " +
                "${displayedMbarAbs} mbar — pressure does not round-trip through " +
                "the screen's rlsol and Kfmiop's reverse conversion"
        )
    }
}
