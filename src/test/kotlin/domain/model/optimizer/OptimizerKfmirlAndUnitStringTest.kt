package domain.model.optimizer

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #171 (KFMIRL is the KFMIRL-screen inverse) and #174 (no Optimizer decision reads an XDF unit string).
 *
 * Expected values are worked by hand from the Funktionsrahmen's definitions, not read back from
 * the calculator: KFMIOP is torque normalised to MDNORM (ME7 FB MDMAX 1.40), KFMIRL is its inverse
 * ("KFMIRL ist invers zum Kennfeld KFMIOP", me7-raw.txt:128517), KFLDRL's x axis is the
 * controller duty ldtvr_w, KFLDIMX's is plsolr_w in hPa.
 */
class OptimizerKfmirlAndUnitStringTest {

    // ── #171 ─────────────────────────────────────────────────────────

    @Test
    fun `KFMIRL suggestion pairs rows by rpm and is the linear inverse of KFMIOP`() {
        // KFMIOP rows 1000/2000 rpm: torque = 25/50/75/100 and 27/52/77/102 at load 20/40/60/80.
        // KFMIRL rows sit at 1500 rpm (between them), where KFMIOP is 26/51/76/101 by interpolation,
        // so torque breakpoints 26/51/76/101 invert to load 20/40/60/80 exactly (column 0 keeps the
        // base). 150 % lies above the row's KFMIOP maximum, so that cell keeps the base value.
        val kfmiop = Map3d(
            arrayOf(20.0, 40.0, 60.0, 80.0), arrayOf(1000.0, 2000.0),
            arrayOf(arrayOf(25.0, 50.0, 75.0, 100.0), arrayOf(27.0, 52.0, 77.0, 102.0))
        )
        val kfmirlBase = Map3d(
            arrayOf(26.0, 51.0, 76.0, 101.0, 150.0), arrayOf(1500.0, 7000.0),
            arrayOf(arrayOf(11.0, 22.0, 33.0, 44.0, 190.0), arrayOf(12.0, 23.0, 34.0, 45.0, 191.0))
        )
        val z = OptimizerCalculator.suggestKfmirlDelta(kfmiop, kfmirlBase).suggested.zAxis
        assertEquals(11.0, z[0][0], 1e-9, "column 0 keeps the base")
        assertEquals(40.0, z[0][1], 1e-6)
        assertEquals(60.0, z[0][2], 1e-6)
        assertEquals(80.0, z[0][3], 1e-6)
        assertEquals(190.0, z[0][4], 1e-9, "above the row's KFMIOP maximum the base cell stays")
        // 7000 rpm is beyond KFMIOP's last rpm row: the whole row stays as the BIN has it.
        assertEquals(listOf(12.0, 23.0, 34.0, 45.0, 191.0), z[1].toList())
    }

    // ── #174 ─────────────────────────────────────────────────────────

    private fun duty(): Map3d =
        Map3d(arrayOf(0.0, 50.0, 100.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(10.0, 40.0, 80.0) })

    @Test
    fun `KFLDIMX is binned by plsolr_w in hPa whatever its x axis unit text says`() {
        // 12 tracking WOT rows at 3000 rpm, plsolr_w 1500 hPa, ldtvm 60 %: KFLDIMX column 1500 hPa.
        val axis = arrayOf(500.0, 1000.0, 1500.0, 2000.0)
        val kfldimx = Map3d(axis, arrayOf(2000.0, 3000.0), Array(2) { Array(4) { 5.0 } })
        val entries = List(12) {
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0, requestedLoad = 191.0, actualLoad = 180.0, requestedMap = 2513.0,
                actualMap = 2500.0, barometricPressure = 1013.0, wgdc = 60.0, throttleAngle = 90.0,
                loggedRelativeRequest = 1500.0
            )
        }
        for (unit in listOf("hPa", "kPa", "psi", "bar", "")) {
            @Suppress("DEPRECATION")
            val z = OptimizerCalculator.suggestKfldimxDelta(
                entries, null, kfldimx, overheadPercent = 8.0, kfldimxXUnit = unit
            ).suggested.zAxis
            assertEquals(60.0 * 1.08, z[1][2], 1e-9, "unit '$unit': the 1500 hPa column holds the duty")
            assertEquals(5.0, z[1][0], 1e-9, "unit '$unit': column 0 has no data")
        }
    }

    @Test
    fun `KFLDRL is refused whatever its x axis unit text says`() {
        // The unit used to decide: only a '%' unit was refused. The Funktionsrahmen fixes the axis.
        for (unit in listOf("", "%", "ldtvr_w(%)", "psi", "Engine Speed")) {
            @Suppress("DEPRECATION")
            val result = OptimizerCalculator.analyzeMed17(
                values = emptyMap(), kfldrlMap = duty(), kfldimxMap = null, kfldrlXUnit = unit
            )
            assertNotNull(result.kfldrlRefusal, "unit '$unit' must be refused")
            assertNull(result.suggestedMaps.kfldrl, "unit '$unit': no KFLDRL suggestion")
        }
    }
}
