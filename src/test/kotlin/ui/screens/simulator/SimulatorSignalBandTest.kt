package ui.screens.simulator

import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.SimulatedStep
import domain.model.simulator.plant.Stock551m
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SimulatorSignalBandTest {
    private val step: SimulatedStep = Stock551m.plant.let { plant ->
        ClosedLoopEngineSimulator.simulatePull(plant, Stock551m.snapshot, ClosedLoopEngineSimulator.defaultConditionsFor(plant)).steps.first()
    }

    private fun band(signal: SimulatorSignal, error: Double, step: SimulatedStep) =
        signal.bandAround(listOf(step), error).single()?.let { it.lower to it.upper }

    @Test
    fun `a duty band stays between 0 and 100 percent`() {
        assertEquals(0.0 to 60.0, band(SimulatorSignal.DUTY, 40.0, step.copy(wgdcPct = 20.0)))
        assertEquals(55.0 to 100.0, band(SimulatorSignal.DUTY, 40.0, step.copy(wgdcPct = 95.0)))
        assertEquals(46.0 to 54.0, band(SimulatorSignal.DUTY, 4.0, step.copy(wgdcPct = 50.0)))
    }

    @Test
    fun `load and boost bands stop at zero and a trim band does not`() {
        assertEquals(0.0 to 170.0, band(SimulatorSignal.LOAD, 90.0, step.copy(rlTruePct = 80.0)))
        assertEquals(0.0 to 60.0, band(SimulatorSignal.BOOST, 40.0, step.copy(relativeBoostMbar = 20.0)))
        assertEquals(-3.0 to 5.0, band(SimulatorSignal.TRIM, 4.0, step.copy(predictedStftPct = 1.0)))
    }

    @Test
    fun `a step without a value leaves a gap in its band`() {
        assertNull(band(SimulatorSignal.DUTY, 4.0, step.copy(wgdcPct = Double.NaN)))
    }
}
