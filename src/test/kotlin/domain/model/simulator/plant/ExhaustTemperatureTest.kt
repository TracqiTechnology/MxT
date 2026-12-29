package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.coverage.SimulatorCoverage
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Component protection (KFLBTS past TABGBTS) goes by the exhaust temperature the car logged. */
class ExhaustTemperatureTest {

    private fun flat(value: Double) = Map3d(arrayOf(50.0, 250.0), arrayOf(1000.0, 7000.0), Array(2) { arrayOf(value, value) })

    /** TABGBTS is far over anything load and speed would estimate, so only a logged temperature reaches it. */
    private fun tune(protection: Double) = EcuCalibrationSnapshot(
        label = "$protection", platform = EcuPlatform.ME7, lamfa = flat(0.95), kflbts = flat(protection), tabgbts = 1100.0,
        displacementLiters = 2.7, cylinders = 6
    )

    private fun plant(exhaustC: Double) = EnginePlantCalibrator.calibrate(
        listOf(30.0, 50.0, 70.0).flatMap { duty -> TestTurbo().pull(duty) { it.copy(egtC = exhaustC, targetLambda = 0.90, stftFactor = 1.0) }.samples },
        tune(0.85)
    )

    /** Lambda the candidate, 0.05 richer in KFLBTS, asks for under the base's, at 5000 rpm. */
    private fun richerBy(plant: EnginePlantModel): Double {
        val result = ClosedLoopEngineSimulator.compareBins(plant, tune(0.85), tune(0.80))
        fun at5000(run: PullSimulationResult) = run.steps.first { it.rpm >= 5000.0 }.targetLambda
        return at5000(result.baseResult) - at5000(result.candidateResult)
    }

    private fun SimulatorCoverage.lists() = entries.singleOrNull { it.name == "exhaust temperature" }

    @Test
    fun `KFLBTS switches on the logged exhaust temperature`() {
        assertEquals(0.05, richerBy(plant(1150.0)), 1e-6)
        assertEquals(0.0, richerBy(plant(700.0)), 1e-6)
    }

    @Test
    fun `the exhaust temperature is listed as estimated only where the logs have none`() {
        fun coverage(exhaustC: Double) = ClosedLoopEngineSimulator.compareBins(plant(exhaustC), tune(0.85), tune(0.85)).baseCoverage
        assertNull(coverage(1150.0).lists())
        assertEquals("exhaust temperature", coverage(Double.NaN).lists()?.name)
        // With nothing logged the estimate stays under TABGBTS.
        assertEquals(0.0, richerBy(plant(Double.NaN)), 1e-6)
    }

    /** A cell no log reaches takes the nearest logged one, moved by the estimate's difference: 1.9 °C per % load. */
    @Test
    fun `a cell without logs takes the nearest logged temperature moved by the estimate's difference`() {
        val rows = (0 until 40).map { EngineLogSample(timeSec = it * 0.05, rpm = 3000.0, throttlePct = 100.0, actualLoadPct = 100.0, egtC = 800.0) }
        val fueling = EnginePlantCalibrator.calibrate(rows, tune(0.85)).fueling

        assertEquals(800.0, fueling.exhaustTemperatureAt(3000.0, 100.0), 1e-6)
        // 420 % is 320 % load past the logged cell: 800 + 1.9 x 320.
        assertEquals(1408.0, fueling.exhaustTemperatureAt(3000.0, 420.0), 1e-6)
    }
}
