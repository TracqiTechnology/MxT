package domain.session

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.optimizer.PidGainOptimizer
import domain.model.pidgains.GainFactors
import domain.model.simulator.PidSimulator
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class PidOptimizerRoundingTest {

    private fun axis(name: String, equation: String) = AxisDefinition(name, 0, 0x100, 8, 8, 1, 8, "-", equation, "X", emptyList())
    private fun entry(symbol: String, role: PidGainRole) = PidGainEntry(
        symbol, role, TableDefinition(symbol, "", axis("x", "X"), axis("y", "X"), axis("z", "X/128")) to gains(1.0),
    )
    private fun gains(counts: Double) =
        Map3d(arrayOf(100.0, 200.0), arrayOf(3000.0, 4000.0), Array(2) { Array(2) { counts / 128 } })

    @Test
    fun `an optimizer D gain is never stored above the suggestion, P and I are stored at the nearest count`() {
        val simulation = PidSimulator.PidSimulationResult(
            emptyList(), PidSimulator.PidDiagnosis(false, 0, false, 0.0, false, 0.0, false, 0.0, 0.0, emptyList()),
        )
        // The optimizer has held D at or below 0.6 x P; 10.6 counts of 1/128 may be that limit itself.
        val optimization = PidGainOptimizer.PidOptimizationResult(
            gains(10.6), gains(10.6), gains(10.6), null, null, null, 4, 4, 4, simulation, simulation, emptyList(), 0,
        )

        val result = calculateDynamicPid(
            DynamicPidInputs(
                entries = listOf(
                    entry("KFLDRQ0", PidGainRole.DYNAMIC_P), entry("KFLDRQ1", PidGainRole.DYNAMIC_I),
                    entry("KFLDRQ2", PidGainRole.DYNAMIC_D),
                ),
                normalizedPidMaps = emptyMap(), dynamicToReal = emptyMap(), optimization = optimization, sweepInputs = null,
                factorState = GainFactors.State.None, edited = emptyMap(), declined = emptyMap(), holdsOscillationRun = false,
                lastSuggested = emptyMap(),
            ),
            emptyList(),
            BinWriter::storedValue,
        )

        assertEquals(11.0 / 128, result.dynamicSuggestions.getValue("KFLDRQ0").zAxis[0][0], 1e-12)
        assertEquals(11.0 / 128, result.dynamicSuggestions.getValue("KFLDRQ1").zAxis[0][0], 1e-12)
        assertEquals(10.0 / 128, result.dynamicSuggestions.getValue("KFLDRQ2").zAxis[0][0], 1e-12)
    }
}
