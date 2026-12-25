package domain.model.simulator

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * #299: vpsspls_w, the setpoint ratio across the throttle, comes from KFVPDKSD/E and is 1 with the throttle open under
 * boost. MxT had a constant 1.016 there, so KFMIOP's loads for a typed pressure came out about 1.7 % high and the
 * Optimizer's KFPBRK suggestion about 1.6 % low.
 *
 * Hand values from the Funktionsrahmen (me7-internal me7/me7-raw.txt l.54322, l.130334-130343, no external EGR):
 *
 *     rl = (ps * fpbrkds - pirg) * fupsrl,   pirg = 70 * pu / 1013,   fupsrl = kfurl * ftbr,   fpbrkds = 1.016
 *
 *  - KFMIOP page: pu 1030, tans 0, tmot 96, kfurl 0.106: pirg 71.1747, ftbr 0.914386, fupsrl 0.096925.
 *    2500 mbar -> (2540 - 71.1747) * 0.096925 = 239.291 %; 3000 mbar -> (3048 - 71.1747) * 0.096925 = 288.529 %.
 *  - Optimizer: pu 1013, tans 20, tmot 96, kfurl 0.110: pirg 70, ftbr 0.878884, fupsrl 0.0966772.
 *    2000 mbar -> (2032 - 70) * 0.0966772 = 189.681 %.
 */
class ThrottleOpenPressureRatioTest {

    @Test
    fun `KFMIOP's load for a typed pressure has no fixed vpsspls on any ECU with a static VE model`() {
        val typed = EcuPhysicsModel.LoadPressureParams(
            baroMbar = 1030.0, intakeTempC = 0.0, coolantTempC = 96.0, kfurl = 0.106, useNativeMed17Model = false
        )
        for (platform in listOf(EcuPlatform.ME7, EcuPlatform.MED9, EcuPlatform.MOTRONIC, EcuPlatform.MED17)) {
            val physics = EcuModules.forPlatform(platform).physics
            for ((mbar, load) in mapOf(2500.0 to 239.291, 3000.0 to 288.529)) {
                assertEquals(load, physics.pressureToLoad(mbar, typed), 0.001, "$platform: load at $mbar mbar")
                assertEquals(mbar, physics.loadToPressure(load, typed), 0.01, "$platform: pressure at $load %")
            }
        }
    }

    private val calibration = Me7Simulator.CalibrationSet(kfurl = 0.110, ldrxn = 300.0)

    private fun onTarget(rpm: Double, load: Double) = WotLogEntry(
        rpm = rpm, requestedLoad = load, actualLoad = load, requestedMap = 2000.0, actualMap = 2000.0,
        barometricPressure = 1013.0, wgdc = 50.0, throttleAngle = 90.0, intakeAirTemp = 20.0
    )

    private fun suggestedKfpbrk(load: Double): Double {
        val entries = List(5) { onTarget(3000.0, load) }
        val results = entries.map { Me7Simulator.simulateEntry(it, calibration) }
        val stock = Map3d(arrayOf(100.0, 200.0), arrayOf(3000.0), arrayOf(arrayOf(1.016, 1.016)))
        val delta = OptimizerCalculator.suggestKfpbrkDelta(entries, stock, simulationResults = results)
        return assertNotNull(delta, "a KFPBRK suggestion").suggested.zAxis[0][1]
    }

    @Test
    fun `KFPBRK stays as it is when the logged load is what the car's VE model gives`() {
        assertEquals(1.016, suggestedKfpbrk(load = 189.681), 0.0001)
    }

    @Test
    fun `KFPBRK follows a car that fills 2 percent better than its VE model`() {
        // 1.016 * 1.02 = 1.03632
        assertEquals(1.03632, suggestedKfpbrk(load = 189.681 * 1.02), 0.0001)
    }

    @Test
    fun `the boost controller's setpoint is the requested manifold pressure`() {
        assertEquals(2000.0, Me7Simulator.simulateEntry(onTarget(3000.0, 189.681), calibration).simulatedPlsol, 0.001)
    }
}
