package domain.model.simulator

import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * KFURL of the 551M XDF is a 2D map: x = engine speed (680 .. 6000 rpm, 10 columns), y = cam angle
 * (2 .. 43 degrees, 6 rows), read with the first cam row as KFPRG is. The lookup must find the rpm on the
 * speed axis whatever the axis it is stored on; reading it on the cam axis gives 0 and with it a
 * simulated load of 0 on every row.
 */
class CalibrationSetKfurlTest {

    private val rpmAxis = arrayOf(1000.0, 2000.0, 3000.0)
    private val camAxis = arrayOf(2.0, 18.0)

    @Test
    fun `KFURL stored with rpm on x and cam on y reads the first cam row at the rpm`() {
        // rows are cam angles: 2 degrees 0.060 .. 0.080, 18 degrees 0.090 .. 0.110
        val map = Map3d(rpmAxis, camAxis, arrayOf(arrayOf(0.060, 0.070, 0.080), arrayOf(0.090, 0.100, 0.110)))
        val calibration = Me7Simulator.CalibrationSet(kfurlMap = map)
        assertEquals(0.065, calibration.kfurlAt(1500.0), 1e-9)
        assertEquals(0.080, calibration.kfurlAt(3000.0), 1e-9)
    }

    @Test
    fun `KFURL stored with cam on x and rpm on y reads the same values`() {
        val map = Map3d(camAxis, rpmAxis, arrayOf(arrayOf(0.060, 0.090), arrayOf(0.070, 0.100), arrayOf(0.080, 0.110)))
        val calibration = Me7Simulator.CalibrationSet(kfurlMap = map)
        assertEquals(0.065, calibration.kfurlAt(1500.0), 1e-9)
    }

    @Test
    fun `a WOT row simulates a positive load from the pressure with a 2D KFURL`() {
        // As in the 551M BIN, the cam rows above the variable range hold 0.
        val map = Map3d(
            rpmAxis, arrayOf(2.0, 18.0, 40.0),
            arrayOf(arrayOf(0.060, 0.070, 0.080), arrayOf(0.090, 0.100, 0.110), arrayOf(0.0, 0.0, 0.0))
        )
        val entry = WotLogEntry(
            rpm = 2000.0, requestedLoad = 150.0, actualLoad = 140.0, requestedMap = 2000.0, actualMap = 1900.0,
            barometricPressure = 1000.0, wgdc = 50.0, throttleAngle = 90.0
        )
        val simulated = Me7Simulator.simulateEntry(entry, Me7Simulator.CalibrationSet(kfurlMap = map))
        // rl = (pvdks * 1.016 * 1.016 - pirg) * kfurl * ftbr, with kfurl = 0.070 at 2000 rpm: about 130 %
        assertTrue(simulated.simulatedRlFromPressure in 100.0..200.0, "simulated rl ${simulated.simulatedRlFromPressure}")
    }
}
