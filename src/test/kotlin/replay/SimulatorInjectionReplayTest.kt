package replay

import domain.model.simulator.fuel.InjectionReplayError
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.Stock551m
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Injection time and MAF voltage of replayed pulls against the `ti_b1` and `uhfm_w` the car logged. These logs are of a car
 * with larger injectors and MAF than the stock BIN they are replayed on, so no bound is put on the error itself.
 */
@Tag("replay")
class SimulatorInjectionReplayTest {

    private val pulls = PlantLogLoader.segmentWotPulls(Stock551m.samples)

    @Test
    fun `a replay reports its error on injection time and MAF voltage, and doubling KRKTE doubles the time and raises it`() {
        val base = Stock551m.snapshot
        val doubled = base.copy(krkte = assertNotNull(base.effectiveKrkte) * 2, krktePfi = null, krkteGdi = null)
        assertTrue(pulls.isNotEmpty())
        for (pull in pulls) {
            val run = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(Stock551m.plant, base, pull, base)
            val twice = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(Stock551m.plant, doubled, pull, base)
            val error = InjectionReplayError.of(pull, run)
            val errorTwice = InjectionReplayError.of(pull, twice)
            val logged = pull.samples.map { it.injectionTimeMs }.filter { it.isFinite() }.average()
            println(
                "${pull.sourceFile.substringAfterLast('/')}: ti ${error.injectionTimeMs} of $logged ms " +
                    "(doubled KRKTE ${errorTwice.injectionTimeMs}), MAF ${error.mafVoltage} V"
            )
            run.steps.zip(twice.steps).forEach { (one, two) -> assertEquals(2 * one.effectiveInjectionMs, two.effectiveInjectionMs, 1e-9) }
            assertTrue(assertNotNull(errorTwice.injectionTimeMs) > assertNotNull(error.injectionTimeMs))
            // A median for each channel the log holds.
            assertEquals(pull.samples.any { it.mafVoltage.isFinite() }, error.mafVoltage != null)
        }
    }
}
