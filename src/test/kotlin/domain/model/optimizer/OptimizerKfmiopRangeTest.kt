package domain.model.optimizer

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.simulator.Me7Simulator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #170: KFMIOP rows that would leave the stored range stay unchanged and are named.
 *
 * Expected values are worked by hand: KFMIOP is torque normalised to MDNORM (ME7 FB MDMAX 1.40), so a row
 * scaled past the largest value the map stores cannot be written (#145: refuse, never clamp).
 */
class OptimizerKfmiopRangeTest {

    // ── #170 ─────────────────────────────────────────────────────────

    /** 4 rpm rows x 4 load columns; torque in % = (col+1)*25 + row*2, so row maxima are 100/102/104/106. */
    private fun kfmiop(): Map3d {
        val rpm = arrayOf(1000.0, 2000.0, 3000.0, 4000.0)
        val load = arrayOf(20.0, 40.0, 60.0, 80.0)
        return Map3d(load, rpm, Array(4) { r -> Array(4) { c -> (c + 1) * 25.0 + r * 2.0 } })
    }

    private fun sim(rpm: Double, rlsol: Double) = Me7Simulator.SimulationResult(
        rpm = rpm, ldrxnTarget = 191.0, rlsol = rlsol, actualPssol = 2500.0, simulatedPssol = 2500.0,
        pssolError = 0.0, simulatedPlsol = 2500.0, actualPvdks = 2400.0, boostError = 100.0,
        predictedWgdc = 50.0, actualWgdc = 55.0, kfldrlCorrection = 5.0, actualRl = rlsol,
        simulatedRlFromPressure = rlsol, kfpbrkCorrectionFactor = 1.0, torqueLimited = true,
        torqueHeadroom = 191.0 - rlsol, dominantError = Me7Simulator.ErrorSource.TORQUE_CAPPED,
        totalLoadDeficit = 191.0 - rlsol
    )

    @Test
    fun `a KFMIOP row whose scaled peak passes the encodable maximum is left unchanged, the others scale`() {
        // 1000 rpm: 191/170 = 1.1235, peak 100 -> 112.35 <= 120, fits.
        // 3000 rpm: 191/150 = 1.2733, peak 104 -> 132.4 > 120, does not fit.
        val delta = OptimizerCalculator.suggestKfmiopDelta(
            listOf(sim(1000.0, 170.0), sim(3000.0, 150.0)), kfmiop(), 191.0, maxEncodable = 120.0
        )
        assertNotNull(delta)
        val fit = 191.0 / 170.0
        for (c in 0 until 4) {
            assertEquals((c + 1) * 25.0 * fit, delta.suggested.zAxis[0][c], 1e-9, "fitting row scales fully")
            assertEquals((c + 1) * 25.0 + 4.0, delta.suggested.zAxis[2][c], 1e-9,
                "a row that would pass the maximum is left as it is, not scaled down to fit")
        }
        assertTrue(delta.suggested.zAxis.all { row -> row.all { it <= 120.0 } })
    }

    @Test
    fun `no KFMIOP suggestion when every scaled row would pass the maximum`() {
        // Every row of an already-full map (OTS Stage 1 shape: all rows at the maximum).
        val full = Map3d(arrayOf(20.0, 40.0), arrayOf(3000.0, 4000.0), Array(2) { arrayOf(99.0, 100.0) })
        val delta = OptimizerCalculator.suggestKfmiopDelta(
            listOf(sim(3000.0, 150.0), sim(4000.0, 150.0)), full, 191.0, maxEncodable = 100.0
        )
        assertNull(delta)
    }

    @Test
    fun `a scaled peak exactly at the maximum fits`() {
        // 100 * 1.2 = 120 exactly (rlsol 159.1666.. -> factor 1.2): the maximum itself is encodable.
        val one = Map3d(arrayOf(20.0, 40.0), arrayOf(3000.0), arrayOf(arrayOf(50.0, 100.0)))
        val delta = OptimizerCalculator.suggestKfmiopDelta(
            listOf(sim(3000.0, 191.0 / 1.2)), one, 191.0, maxEncodable = 120.0
        )
        assertNotNull(delta)
        assertEquals(120.0, delta.suggested.zAxis[0][1], 1e-6)
    }

    @Test
    fun `rows left unchanged are named once with rpm, factor, peak, maximum and the MDNORM remedy`() {
        val s = OptimizerCalculator.suggestKfmiopRows(
            listOf(sim(1000.0, 170.0), sim(3000.0, 150.0), sim(3050.0, 150.0)), kfmiop(), 191.0,
            maxEncodable = 120.0
        )
        assertEquals(1, s.leftUnchanged.size, "one line per row, not per sample")
        val line = s.leftUnchanged.single()
        assertTrue("3000 rpm" in line, line)
        assertTrue("132.4" in line, "peak the row would reach: $line")
        assertTrue("120.000" in line, "maximum encodable: $line")
        assertTrue("MDNORM" in line, line)
    }

    @Test
    fun `without a maximum the suggestion is as before`() {
        val delta = OptimizerCalculator.suggestKfmiopDelta(listOf(sim(3000.0, 150.0)), kfmiop(), 191.0)
        assertNotNull(delta)
        assertEquals(104.0 * 191.0 / 150.0, delta.suggested.zAxis[2][3], 1e-9)
    }

    /** 20 WOT rows at 4000 rpm, rlsol 152.8 (0.8 * 191): torque-capped, factor 191 / 152.8 = 1.25. */
    private fun cappedLog(): Map<Me7LogFileContract.Header, List<Double>> {
        fun col(v: Double) = List(20) { v }
        return mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to col(4000.0),
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to col(152.8),
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to col(152.8),
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to col(2000.0),
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to col(2000.0),
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to col(1013.0),
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to col(50.0),
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to col(90.0)
        )
    }

    // The bound reaches the suggestion through the analysis entry point, and the row is named in the result.
    @Test
    fun `analyzeMed17 leaves a KFMIOP row past the encodable maximum unchanged and names it in the warnings`() {
        // The 4000 rpm row peaks at 90 %: 90 * 1.25 = 112.5 %, above 65535 * 0.001526 = 100.006 %.
        val kfmiop = Map3d(
            arrayOf(50.0, 100.0, 191.0), arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(30.0, 60.0, 88.0), arrayOf(30.0, 60.0, 90.0))
        )
        val kfmirl = Map3d(
            arrayOf(0.0, 30.0, 60.0, 90.0), arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(5.0, 50.0, 100.0, 191.0), arrayOf(5.0, 50.0, 100.0, 191.0))
        )
        val result = OptimizerCalculator.analyzeMed17(
            values = cappedLog(), kfldrlMap = null, kfldimxMap = null, kfmiopMap = kfmiop, kfmirlMap = kfmirl,
            ldrxnTarget = 191.0, minThrottleAngle = 80.0, kfmiopMaxEncodable = 100.006
        )
        assertNull(result.suggestedMaps.kfmiop, "no KFMIOP is offered when its only scaled row does not fit")
        assertNull(result.suggestedMaps.kfmirl, "no KFMIRL without a KFMIOP change")
        val named = result.warnings.filter { "KFMIOP" in it && "4000" in it }
        assertEquals(1, named.size, "the row left unchanged is named once: ${result.warnings}")
        assertTrue("112.5" in named.single(), "the peak the row would reach: $named")
        assertTrue("100.006" in named.single(), "the maximum encodable value: $named")
    }
}
