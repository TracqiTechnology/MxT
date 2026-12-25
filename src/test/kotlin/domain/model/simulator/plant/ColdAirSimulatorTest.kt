package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.Me7Simulator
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

    /** 180 % / (0.1 x ftbr) + 50 hPa, with ftbr 273 / 253 x 0.72 at -20 °C and 273 / 298 x 0.80 at 25 °C: 2366.9 and 2506.0 hPa. */
    @Test
    fun `the simulated pull asks for, and fills with, what the car's own air maps say`() {
        val cal = tune().copy(
            kffwtbr = byRpm(arrayOf(20.0, 150.0)) { 0.0 }, fwftbrta = Map3d(arrayOf(-20.0, 20.0), arrayOf(0.0), arrayOf(arrayOf(0.72, 0.80))),
            kfurl = byRpm(arrayOf(0.0)) { 0.1 }, kfprg = byRpm(arrayOf(0.0)) { 50.0 }, kfpbrk = byRpm(arrayOf(20.0, 240.0)) { 1.0 }
        )
        val plant = EnginePlantCalibrator.calibrate(logs, cal)
        fun request(iat: Double) = ClosedLoopEngineSimulator.simulatePull(plant, cal, SimulationConditions(iatC = iat)).steps.map { it.pssolMbar }
        for (p in request(-20.0)) assertEquals(2366.9, p, 0.5)
        for (p in request(25.0)) assertEquals(2506.0, p, 0.5)
        // With the throttle open the ECU's own load is (p - 50) x 0.1 x 273 / 298 x 0.80, without a factor of 1.016 on the pressure.
        val open = ClosedLoopEngineSimulator.simulatePull(plant, cal, SimulationConditions(iatC = 25.0)).steps.filter { !it.throttleCloses }
        assertTrue(open.size > 20, "${open.size}")
        for (s in open) assertEquals((s.pvdksMbar - 50.0) * 0.0732886, s.rlEcuPct, 0.01, "at ${s.rpm} rpm")

        // The logs at 25 °C have (p - 70) x 0.106 %, and the same pressure fills 298 / 253 x 0.72 / 0.80 = 1.0601 times that at -20 °C.
        fun load(iat: Double) = plant.airflow.trueLoadPct(4000.0, 2300.0, 1013.0, iat, 92.0, cal)
        assertEquals((2300.0 - 70.0) * 0.106, load(25.0), 2.0)
        assertEquals(1.0601, load(-20.0) / load(25.0), 1e-3)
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
        // Four steps, 0.08 s, are a peak; five are a cut. This tune asks for more than the turbo makes up to 2900 rpm.
        val late = shut.copy(ldrxn = Map3d(arrayOf(0.0), arrayOf(2000.0, 2900.0, 3100.0, 7000.0), arrayOf(arrayOf(330.0), arrayOf(330.0), arrayOf(180.0), arrayOf(180.0))))
        val closing = ClosedLoopEngineSimulator.simulatePull(plant, late, cold).let { r -> r.steps.filter { it.throttleCloses }.map { it.rpm }.also { assertEquals(it.min() to it.max(), r.metrics.throttleClosesRpm) } }
        assertTrue(closing[0] in 2900.0..3100.0, "${closing[0]}")
        fun until(step: Int) = ClosedLoopEngineSimulator.simulatePull(plant, late, cold.copy(endRpm = closing[step] + 0.01))
        assertEquals(4, until(3).steps.count { it.throttleCloses })
        assertNull(until(3).metrics.throttleClosesRpm)
        assertNotNull(until(4).metrics.throttleClosesRpm)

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

    /**
     * The controller's set point is the requested manifold pressure: vpsspls_w is 1 with the throttle open under boost (#299).
     * Real logs have pssol_w / plsol_w at a median of 1.0002. Load tops out at the 180 % asked for although the wastegate stays shut.
     */
    @Test
    fun `past the request the closing throttle holds load and torque, and the set point is the request itself`() {
        val shut = tune { 95.0 }
        val plant = EnginePlantCalibrator.calibrate(logs, shut)
        val run = ClosedLoopEngineSimulator.simulatePull(plant, shut, SimulationConditions(iatC = 25.0))
        for (s in run.steps) assertEquals(s.pssolMbar, s.plsolMbar, 1e-9)
        val closed = run.steps.filter { it.throttleCloses }
        assertTrue(closed.size > 20 && closed.maxOf { it.pvdksMbar - it.pssolMbar } > 100.0, "${closed.size}")
        for (s in closed) assertEquals(180.0, s.rlTruePct, 1.0, "at ${s.rpm} rpm")
        assertEquals(180.0, run.metrics.peakLoadPct, 1.0)
        // The same engine without that rule breathes everything the turbo makes.
        val free = tune(EcuPlatform.MED9) { 95.0 }
        val unheld = ClosedLoopEngineSimulator.simulatePull(EnginePlantCalibrator.calibrate(logs, free), free, SimulationConditions(iatC = 25.0))
        assertTrue(unheld.metrics.peakLoadPct > run.metrics.peakLoadPct + 5.0, "${unheld.metrics.peakLoadPct} against ${run.metrics.peakLoadPct}")
    }

    /** The logs have (p - 70) x 0.106 %, and so has this tune at 25 °C: 0.106 / (273 / 298 x 0.80) = 0.144634. */
    @Test
    fun `a throttle that holds boost at the request is no fault of the pressure model`() {
        fun shut(kfurl: Double) = tune { 95.0 }.copy(
            kffwtbr = byRpm(arrayOf(20.0, 150.0)) { 0.0 }, fwftbrta = Map3d(arrayOf(-20.0, 20.0), arrayOf(0.0), arrayOf(arrayOf(0.72, 0.80))),
            kfurl = byRpm(arrayOf(0.0)) { kfurl }, kfprg = byRpm(arrayOf(0.0)) { 70.0 }, kfpbrk = byRpm(arrayOf(20.0, 240.0)) { 1.0 }
        )
        fun pull(cal: EcuCalibrationSnapshot) =
            ClosedLoopEngineSimulator.simulatePull(EnginePlantCalibrator.calibrate(logs, cal), cal, SimulationConditions(iatC = 25.0))
        val right = pull(shut(0.144634))
        assertTrue(right.steps.count { it.throttleCloses } > right.steps.size / 2, "${right.steps.count { it.throttleCloses }}")
        assertEquals(Me7Simulator.ErrorSource.ON_TARGET, right.metrics.dominantBottleneck)
        assertEquals(Me7Simulator.ErrorSource.VE_MISMATCH, pull(shut(0.13)).metrics.dominantBottleneck, "KFURL 10 % low")
    }

    /**
     * Held to 130 % instead of 180 %, the engine pulls more slowly, so the turbo has longer at every speed; but behind the closed
     * throttle it gets less exhaust as well. Asking for less must not come out as more boost.
     */
    @Test
    fun `asking for less load does not bring more boost`() {
        fun asking(load: Double) = tune { 95.0 }.copy(ldrxn = Map3d(arrayOf(0.0), rpms, Array(rpms.size) { arrayOf(load) }))
        val plant = EnginePlantCalibrator.calibrate(logs, asking(180.0))
        fun boost(load: Double): Double {
            val steps = ClosedLoopEngineSimulator.simulatePull(plant, asking(load), SimulationConditions(iatC = 25.0)).steps
            return generateSequence(2500.0) { it + 100.0 }.takeWhile { it <= 6000.0 }.map { rpm -> steps.first { it.rpm >= rpm }.relativeBoostMbar }.average()
        }
        assertTrue(boost(130.0) < boost(180.0), "${boost(130.0)} against ${boost(180.0)}")
    }
}
