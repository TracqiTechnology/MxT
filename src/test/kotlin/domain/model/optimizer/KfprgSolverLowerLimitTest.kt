package domain.model.optimizer

import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #221 at the LOWER end of the KFPRG search range (0 hPa). Loads from the FR relation (me7-raw.txt l.53540-53580,
 * l.54322; no vpsspls): rl = (ps * fpbrkds - KFPRG * pu / 1013) * KFURL * ftbr, tans 20, tmot 96.
 */
class KfprgSolverLowerLimitTest {

    private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

    private fun entries(kfprg: Double): List<WotLogEntry> = (0 until 48).map { i ->
        val ps = 1000.0 + 25.0 * i
        val pu = if (i % 2 == 0) 1013.0 else 900.0
        val rl = (ps * 1.016 - kfprg * pu / 1013.0) * 0.105 * ftbr
        WotLogEntry(
            rpm = 2000.0 + 83.0 * i, requestedLoad = rl, actualLoad = rl, requestedMap = ps, actualMap = ps,
            barometricPressure = pu, wgdc = 50.0, throttleAngle = 90.0
        )
    }

    @Test
    fun `#221 an optimum below the search range is not reported as a fit`() {
        assertNull(KfprgSolver.solve(entries(-100.0), kfurl = 0.105))
    }

    @Test
    fun `#221 the stock minimum of 35 hPa is inside the search range`() {
        assertEquals(35.0, KfprgSolver.solve(entries(35.0), kfurl = 0.105)?.optimalKfprg ?: Double.NaN, 0.5)
    }
}
