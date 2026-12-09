package domain.model.simulator

import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #218: Link 2 compares the simulated manifold setpoint with the logged pssol_w. pssol_w is BRLPSSOL's output
 * (me7-raw.txt l.130334-130337), the value before the division by vpsspls_w that gives plsol_w (l.130343). The
 * simulated value must be (rlsol / fupsrl + pirg) / fpbrkds, not that divided once more by vpsspls.
 *
 * Hand values: KFURL 0.110, ftbr(tans 20, tmot 96) = 0.878884, pirg 70 (pu 1013), fpbrkds 1.016:
 * rlsol 200 -> (200 / (0.110 * 0.878884) + 70) / 1.016 = 2105.058 hPa.
 */
class Me7SimulatorPssolTest {

    private val calibration = Me7Simulator.CalibrationSet(kfurl = 0.110, ldrxn = 300.0)

    private fun entry(requestedMap: Double) = WotLogEntry(
        rpm = 3000.0, requestedLoad = 200.0, actualLoad = 200.0,
        requestedMap = requestedMap, actualMap = requestedMap, barometricPressure = 1013.0,
        wgdc = 50.0, throttleAngle = 90.0, intakeAirTemp = 20.0
    )

    @Test
    fun `a logged pssol_w the FR formula produces is not flagged as a wrong pssol (#218)`() {
        val result = Me7Simulator.simulateEntry(entry(requestedMap = 2105.058), calibration)

        assertEquals(2105.058, result.simulatedPssol, 0.5)
        assertTrue(kotlin.math.abs(result.pssolError) < 1.0, "pssolError ${result.pssolError}")
        assertFalse(result.pssolWrong)
    }

    @Test
    fun `a logged pssol_w 60 hPa above the FR value is still flagged`() {
        val result = Me7Simulator.simulateEntry(entry(requestedMap = 2105.058 + 60.0), calibration)

        assertTrue(result.pssolWrong, "pssolError ${result.pssolError}")
    }
}
