package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.SimulatorCoverage
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Injection time, injector duty and the MAF sensor's voltage of a simulated pull. */
class InjectionModelTest {

    private fun tune(krkte: Double?, mlhfm: Map3d? = null, platform: EcuPlatform = EcuPlatform.ME7) = EcuCalibrationSnapshot(
        label = "fuel", platform = platform, krkte = krkte, mlhfm = mlhfm, displacementLiters = 2.7, cylinders = 6,
        tvub = Map3d(arrayOf(14.0), arrayOf(0.0), arrayOf(arrayOf(0.8))),
        // FKKVS by rpm (rows) and effective time (columns): 1.0 up to 10 ms, 1.1 from 20 ms.
        fkkvs = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(1.0, 1.1), arrayOf(1.0, 1.1)))
    )

    private val pulls = listOf(30.0, 50.0, 70.0).flatMap { duty ->
        TestTurbo().pull(duty) { it.copy(targetLambda = 0.80, stftFactor = 1.0, ltftFactor = 1.0, batteryVolts = 14.0) }.samples
    }

    private fun run(calibration: EcuCalibrationSnapshot, override: Double? = null): PullSimulationResult {
        val plant = EnginePlantCalibrator.calibrate(pulls, calibration)
        val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(targetLoadOverridePct = override)
        return ClosedLoopEngineSimulator.simulatePull(plant, calibration, conditions, referenceBase = calibration)
    }

    @Test
    fun `injection time is KRKTE times load over lambda, FKKVS over that time, and TVUB added after it`() {
        val step = run(tune(0.06)).steps.first { it.rpm >= 5000.0 }
        // The logs ran lambda 0.80 with no trim.
        val effective = step.rlTruePct / 0.80 * 0.06
        val fkkvs = 1.0 + 0.1 * ((effective - 10.0) / 10.0).coerceIn(0.0, 1.0)
        assertEquals(effective, step.effectiveInjectionMs, 0.01 * effective)
        assertEquals(effective * fkkvs + 0.8, step.injectionTimeMs, 0.01 * effective)
        // One injection per two turns: 120000 / rpm ms.
        assertEquals(step.injectionTimeMs / (120_000.0 / step.rpm) * 100.0, step.injectorDutyPct, 1e-9)
    }

    /**
     * 8D0907551M-0002.bin read apart from MxT, at the addresses and conversions of 8D0907551M-20190711.xdf: KRKTE is the
     * 16 bits at 0x1C2BC, 880 x 0.000111 = 0.09768 ms/%; every FKKVS cell from 0x1C08E is 1.0; TVUB at 0x14EEE over the
     * volts at 0x14EE9 is 0.8001 ms at 12.038 V and 0.7041 ms at 14.080 V, so 0.7079 ms at the logged 14 V.
     */
    @Test
    fun `the stock 551M's injection time is the hand calculation from its BIN`() {
        val step = run(Stock551m.snapshot).steps.first { it.rpm >= 5000.0 }
        // The logs ran no trim; the lambda target is the run's own, 0.80 as logged but for cells no row reaches.
        val byHand = step.rlTruePct / step.targetLambda * 0.09768 + 0.7079

        assertEquals(0.80, step.targetLambda, 0.02)
        assertEquals(byHand, step.injectionTimeMs, 0.001)
        assertEquals(step.injectionTimeMs * step.rpm / 1200.0, step.injectorDutyPct, 1e-9)
    }

    /**
     * MED17 measures load from pressure, (ps - pbrints) x fupsrls, which need not be what the cylinders take in: here the
     * engine's VE is 1.2 of what the ECU's model says.
     */
    @Test
    fun `MED17 meters port fuel for the load it measures, not the load the engine takes in`() {
        val calibration = tune(null, platform = EcuPlatform.MED17).copy(krktePfi = 0.06, krkteGdi = 0.02)
        val logged = pulls.map { it.copy(fupsrls = 0.1, pbrintsMbar = 0.0, pfiShareFrac = 1.0) }
        val fitted = EnginePlantCalibrator.calibrate(logged, calibration)
        val plant = fitted.copy(airflow = fitted.airflow.copy(veScaleByRpm = DoubleArray(fitted.airflow.rpmGrid.size) { 1.2 }))
        val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val step = ClosedLoopEngineSimulator.simulatePull(plant, calibration, conditions, referenceBase = calibration)
            .steps.first { it.rpm >= 5000.0 }

        val measured = step.pvdksMbar * 0.1
        assertEquals(1.2 * measured, step.rlTruePct, 0.01 * measured)
        // The logs ran lambda 0.80 with no trim, all of it on the port injectors. Their side reads no FKKVS.
        val effective = measured / 0.80 * 0.06
        assertEquals(effective, step.effectiveInjectionMs, 0.01 * effective)
        assertEquals(effective + 0.8, step.injectionTimeMs, 0.01 * effective)
    }

    @Test
    fun `a replay and its backtest report the miss on the injection time and MAF voltage the pull logged`() {
        val calibration = tune(0.06)
        val plant = EnginePlantCalibrator.calibrate(pulls, calibration)
        fun pull(ti: Double, uhfm: Double) = TestTurbo().pull(50.0) {
            it.copy(targetLambda = 0.80, stftFactor = 1.0, ltftFactor = 1.0, injectionTimeMs = ti, mafVoltage = uhfm)
        }
        val logged = pull(ti = 5.0, uhfm = Double.NaN)
        val run = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(plant, calibration, logged, calibration)
        val misses = run.steps.map { abs(it.injectionTimeMs - 5.0) }.sorted()
        val median = (misses[(misses.size - 1) / 2] + misses[misses.size / 2]) / 2.0

        val error = assertNotNull(run.injectionError)
        assertEquals(median, assertNotNull(error.injectionTimeMs), 1e-9)
        assertNull(error.mafVoltage, "not logged")
        assertEquals(error, PlantBacktestValidator.evaluateOnPull(plant, logged, calibration).injectionError)

        val neither = PlantBacktestValidator.evaluateOnPull(plant, pull(Double.NaN, Double.NaN), calibration)
        assertNull(assertNotNull(neither.injectionError).injectionTimeMs)
        assertNull(assertNotNull(neither.injectionError).mafVoltage)
    }

    @Test
    fun `injectors asked for more than the cycle show a peak duty over 100 percent`() {
        val calibration = tune(0.10)
        val stock = run(calibration, override = 100.0).metrics
        val raised = run(calibration, override = 400.0).metrics

        assertTrue(assertNotNull(stock.peakInjectorDutyPct) < 100.0, "${stock.peakInjectorDutyPct}")
        assertTrue(assertNotNull(raised.peakInjectorDutyPct) > 100.0, "${raised.peakInjectorDutyPct}")
    }

    @Test
    fun `the MAF sensor reads at the top of MLHFM where the air runs past its scale`() {
        // kg/h over volts: a sensor that ends at 2000 kg/h, and one that ends at 600.
        fun curve(top: Double) = Map3d(arrayOf(0.0), arrayOf(0.0, 2.5, 5.0), arrayOf(arrayOf(0.0), arrayOf(top / 4), arrayOf(top)))
        val wide = run(tune(0.06, curve(2000.0)))
        val narrow = run(tune(0.06, curve(600.0)))

        assertFalse(wide.metrics.mafAtCeiling)
        assertTrue(narrow.metrics.mafAtCeiling)
        val step = wide.steps.first { it.rpm >= 5000.0 }
        // Between 2.5 V (500 kg/h) and 5 V (2000 kg/h) the curve is a line.
        val expected = if (step.airflowKgH <= 500.0) 2.5 * step.airflowKgH / 500.0 else 2.5 + 2.5 * (step.airflowKgH - 500.0) / 1500.0
        assertEquals(expected, step.mafVoltage, 1e-6)
    }

    private fun SimulatorCoverage.injection() = entries.filter { it.name.startsWith("injection time") }

    @Test
    fun `MED9 injects directly and has no injection time, and neither has MED17's direct side`() {
        fun compared(platform: EcuPlatform, calibration: EcuCalibrationSnapshot) =
            ClosedLoopEngineSimulator.compareBins(EnginePlantCalibrator.calibrate(pulls, calibration), calibration, calibration)

        val med9 = compared(EcuPlatform.MED9, tune(0.06, platform = EcuPlatform.MED9))
        assertTrue(med9.baseResult.steps.all { it.injectionTimeMs.isNaN() && it.injectorDutyPct.isNaN() })
        assertNull(med9.baseResult.metrics.peakInjectorDutyPct)
        assertEquals("injection time", med9.baseCoverage.injection().single().name)
        assertTrue(med9.baseCoverage.injection().single().source is CoverageSource.NotModelled)

        val direct = compared(EcuPlatform.MED17, tune(0.06, platform = EcuPlatform.MED17))
        assertTrue(direct.baseResult.steps.all { it.injectionTimeMs.isNaN() }, "no port constant, nothing modelled")
        assertEquals("injection time (direct)", direct.baseCoverage.injection().single().name)

        val both = compared(EcuPlatform.MED17, tune(0.06, platform = EcuPlatform.MED17).copy(krktePfi = 0.08, krkteGdi = 0.02))
        assertTrue(both.baseResult.steps.any { it.injectionTimeMs > 0.8 }, "the port side is modelled")

        assertTrue(compared(EcuPlatform.ME7, tune(0.06)).baseCoverage.injection().isEmpty())
    }
}
