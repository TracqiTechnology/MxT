package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What cold intake air does in the simulator: the car's own KFFWTBR and FWFTBRTA in the pressure model
 * (me7-raw.txt l.54859-54885), LDIATA on the integrator limit, and the throttle that closes when boost passes the request.
 */
class ColdAirSimulatorTest {

    private val rpms = arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 7000.0)

    private fun byRpm(columns: Array<Double>, cell: (Double) -> Double) =
        Map3d(columns, rpms, Array(rpms.size) { Array(columns.size) { c -> cell(columns[c]) } })

    /** A tune that asks for 180 % load, more boost than the turbo makes with the wastegate open; [duty] is what KFLDRL makes of the controller's demand. */
    private fun tune(platform: EcuPlatform = EcuPlatform.ME7, duty: (Double) -> Double = { it }) = EcuCalibrationSnapshot(
        label = "tune", platform = platform,
        ldrxn = Map3d(arrayOf(0.0), rpms, Array(rpms.size) { arrayOf(180.0) }),
        kfmiop = byRpm(arrayOf(40.0, 120.0, 240.0)) { it / 2.4 },
        kfmirl = byRpm(arrayOf(20.0, 60.0, 100.0)) { it * 2.4 },
        kfldrl = byRpm(arrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 95.0), duty),
        kfldimx = byRpm(arrayOf(0.0, 500.0, 1000.0, 2000.0)) { 60.0 },
        krkte = 0.080, displacementLiters = 2.7, cylinders = 6
    )

    /** Three pulls at fixed duty on a turbo that makes 350 hPa + 16 hPa per % over ambient. */
    private val logs = listOf(35.0, 60.0, 82.0).flatMap { duty ->
        (0..80).map { i ->
            val pressure = 1013.0 + (350.0 + 16.0 * duty) * (1 - Math.pow(0.8, i + 1.0))
            val load = (pressure - 70.0) * 0.106
            EngineLogSample(
                timeSec = i * 0.04, rpm = 2200.0 + 55.0 * i, throttlePct = 100.0, baroMbar = 1013.0, iatC = 25.0, coolantC = 92.0,
                requestedLoadPct = load, actualLoadPct = load, requestedMapMbar = pressure, actualMapMbar = pressure, wgdcPct = duty,
                gear = 3, sourceFile = "duty-$duty.csv"
            )
        }
    }

    @Test
    fun `the pressure model takes the intake air factor from the car's own maps`() {
        val blend = byRpm(arrayOf(20.0, 150.0)) { 0.1 }
        val filling = Map3d(arrayOf(-20.0, 20.0), arrayOf(0.0), arrayOf(arrayOf(0.90, 0.98)))
        val cal = tune().copy(kffwtbr = blend, fwftbrta = filling)
        // -20 °C air in a 90 °C engine: -20 + 0.1 x 110 = -9 °C, so 273 / 264 x 0.90; at 0 °C: 9 °C, 273 / 282 x 0.94.
        assertEquals(0.93068, assertNotNull(cal.ftbrAt(3000.0, 100.0, -20.0, 90.0)), 1e-5)
        assertEquals(0.91000, assertNotNull(cal.ftbrAt(3000.0, 100.0, 0.0, 90.0)), 1e-5)
        val column = Map3d(arrayOf(0.0), arrayOf(-20.0, 20.0), arrayOf(arrayOf(0.90), arrayOf(0.98)))
        assertEquals(0.93068, assertNotNull(cal.copy(fwftbrta = column).ftbrAt(3000.0, 100.0, -20.0, 90.0)), 1e-5, "stored as a column")
        assertNull(tune().ftbrAt(3000.0, 100.0, -20.0, 90.0), "neither map: the built-in curve")
    }

    @Test
    fun `LDIATA moves the integrator limit with the intake temperature, and the comparison names it`() {
        val ldiata = Map3d(arrayOf(-20.0, 20.0, 60.0), arrayOf(0.0), arrayOf(arrayOf(-8.0, 0.0, 2.0)))
        val cal = tune().copy(imxAmbOffset = ldiata, imxAmbOffsetName = "LDIATA")
        assertEquals(-8.0, cal.imxAmbOffsetAt(3000.0, -20.0), 1e-9)
        assertEquals(-4.0, cal.imxAmbOffsetAt(6000.0, 0.0), 1e-9)
        assertEquals(listOf("LDIATA"), tune().copy(imxAmbOffset = Map3d(ldiata).apply { zAxis[0][0] = 0.0 }, imxAmbOffsetName = "LDIATA").diffAgainst(cal).map { it.mapName })

        // KFLDIMX is 60 % everywhere, so -20 °C leaves the integrator 52 %; the proportional part makes up some of the boost, not all.
        val plant = EnginePlantCalibrator.calibrate(logs, tune())
        val hungry = tune().copy(ldrxn = Map3d(arrayOf(0.0), rpms, Array(rpms.size) { arrayOf(230.0) }))
        fun cold(c: EcuCalibrationSnapshot) = ClosedLoopEngineSimulator.simulatePull(plant, c, SimulationConditions(iatC = -20.0))
        val (without, with) = cold(hungry) to cold(hungry.copy(imxAmbOffset = ldiata))
        assertEquals(setOf(60.0), without.steps.map { it.kfldimxLimitPct }.toSet())
        assertEquals(setOf(52.0), with.steps.map { it.kfldimxLimitPct }.toSet())
        assertEquals(52.0, with.steps.maxOf { it.lditvPct }, 1e-9)
        assertTrue(with.metrics.peakBoostMbar < without.metrics.peakBoostMbar - 20.0, "${with.metrics.peakBoostMbar} against ${without.metrics.peakBoostMbar}")
    }

    @Test
    fun `boost over the request closes an ME7's throttle, and the comparison says at which speeds`() {
        val shut = tune { 95.0 } // the wastegate stays shut whatever the controller asks for
        val plant = EnginePlantCalibrator.calibrate(logs, shut)
        val cold = SimulationConditions(iatC = -10.0)
        val run = ClosedLoopEngineSimulator.simulatePull(plant, shut, cold)
        val (from, to) = assertNotNull(run.metrics.throttleClosesRpm)
        assertTrue(from in 2500.0..4500.0 && to > 6000.0, "$from to $to")
        for (s in run.steps) assertEquals(s.pvdksMbar > 1013.0 && s.pssolMbar < 0.95 * s.pvdksMbar, s.throttleCloses, "at ${s.rpm} rpm")

        // KFLDIMX that knows this turbo: 350 hPa come with the wastegate open, and every 16 hPa more take 1 % duty.
        val open = tune().copy(kfldimx = byRpm(arrayOf(0.0, 350.0, 1870.0)) { ((it - 350.0) / 16.0).coerceAtLeast(0.0) })
        assertNull(ClosedLoopEngineSimulator.simulatePull(plant, open, cold).metrics.throttleClosesRpm)
        assertTrue(ClosedLoopEngineSimulator.compareBins(plant, shut, open, cold).highlights.any { it.startsWith("At -10 °C intake the throttle stays open; before,") })
        assertTrue(ClosedLoopEngineSimulator.compareBins(plant, open, shut, cold).highlights.any { it.startsWith("At -10 °C intake the throttle closes between ") })
    }

    @Test
    fun `other ECUs do not get the ME7's throttle rule`() {
        val shut = tune(EcuPlatform.MED9) { 95.0 }
        val run = ClosedLoopEngineSimulator.simulatePull(EnginePlantCalibrator.calibrate(logs, shut), shut, SimulationConditions(iatC = -10.0))
        assertNull(run.metrics.throttleClosesRpm)
        assertTrue(run.steps.none { it.throttleCloses })
    }
}
