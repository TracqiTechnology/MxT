package ecu

import data.model.EcuPlatform
import domain.model.simulator.coverage.SimulatedEcu
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every family's simulator says what it reads and how often its boost controller runs. */
class SimulatedEcuTest {

    @Test
    fun `every family simulator is a SimulatedEcu with its own controller cycle`() {
        // ME7 (me7-raw.txt:144467), MED9 (its A2L) and MED17 run LDRPID every 50 ms; Motronic is not confirmed.
        val expected = mapOf(EcuPlatform.ME7 to 50.0, EcuPlatform.MED9 to 50.0, EcuPlatform.MED17 to 50.0)
        for (platform in EcuPlatform.entries) {
            val simulator = EcuModules.forPlatform(platform).simulator
            assertTrue(simulator is SimulatedEcu, "$platform")
            assertEquals(expected[platform] ?: 20.0, (simulator as SimulatedEcu).boostControllerCycleMs, "$platform")
        }
    }
}
