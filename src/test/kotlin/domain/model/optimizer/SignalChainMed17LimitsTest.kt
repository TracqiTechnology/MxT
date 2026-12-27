package domain.model.optimizer

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which of MED17's two load limits may be blamed for a row below its target. */
class SignalChainMed17LimitsTest {

    /** One value at every point: [load] over two engine speeds and two of the other axis. */
    private fun flat(load: Double) = Map3d(
        arrayOf(0.0, 100.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(load, load), arrayOf(load, load))
    )

    private fun limit(torqueLoad: Double?, temperature: Double?): String? = EcuModules.forPlatform(EcuPlatform.MED17)
        .optimizer.limitBelowTorque(
            EcuCalibrationSnapshot(
                label = "limits", platform = EcuPlatform.MED17,
                // 100 % torque is allowed at every speed; KFMIRL turns it into torqueLoad.
                klmdmxnmot = torqueLoad?.let { Map3d(arrayOf(0.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(100.0), arrayOf(100.0))) },
                kfmirl = torqueLoad?.let(::flat),
                kfrlxtsrn = temperature?.let(::flat),
            ),
            rpm = 4000.0, iatC = 25.0, gear = 3
        )

    @Test
    fun `torque holds a row back only below 96 percent of the temperature limit`() {
        assertNull(limit(torqueLoad = 191.9, temperature = 200.0))
        assertEquals("KFRLXTSRN", limit(torqueLoad = 192.0, temperature = 200.0))
        assertEquals("KFRLXTSRN", limit(torqueLoad = 250.0, temperature = 200.0))
    }

    @Test
    fun `without a temperature limit torque holds it back, and without a torque limit it does not`() {
        assertNull(limit(torqueLoad = 250.0, temperature = null))
        assertEquals("KFRLXTSRN", limit(torqueLoad = null, temperature = 200.0))
    }
}
