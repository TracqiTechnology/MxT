package domain.model.optimizer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class KfurlSolverTest {

    @Test
    fun `solveFromActuals returns default when inputs are empty`() {
        assertEquals(0.106, KfurlSolver.solveFromActuals(emptyList(), emptyList(), emptyList()))
    }

    @Test
    fun `solveFromActuals recovers known KFURL from synthetic data`() {
        val knownKfurl = 0.120
        val baro = 1013.0

        // Generate synthetic WOT data from the Funktionsrahmen by hand (re-derived for the PLSOL FR fix, not via
        // Plsol): plsol = (rlsol / fupsrl + pirg) / fpbrkds / vpsspls, me7-raw.txt l.130334-130343, no external EGR.
        // pirg = 70 (pu 1013), fpbrkds = 1.016, ftbr(tans 20, tmot 96) = 0.878884, fupsrl = kfurl * ftbr.
        // vpsspls is 1 with the throttle open under boost (#299); a fixed 1.016 would solve 0.118.
        val loads = (100..250 step 10).map { it.toDouble() }
        val ftbr = 0.878884
        val pressures = loads.map { load -> (load / (knownKfurl * ftbr) + 70.0) / 1.016 }
        val baros = List(loads.size) { baro }

        val solved = KfurlSolver.solveFromActuals(loads, pressures, baros)

        assertEquals(knownKfurl, solved, 0.0005, "0.120 is on the solver's 0.001 grid")
    }

    @Test
    fun `solveFromActuals returns value in search range`() {
        val baro = 1013.0
        val loads = listOf(120.0, 150.0, 180.0, 200.0)
        val pressures = listOf(1200.0, 1500.0, 1800.0, 2000.0)
        val baros = List(loads.size) { baro }

        val solved = KfurlSolver.solveFromActuals(loads, pressures, baros)

        assertTrue(solved in 0.050..0.200, "Solved KFURL ($solved) should be in default search range")
    }

    @Test
    fun `solveFromActuals handles mismatched list sizes`() {
        val solved = KfurlSolver.solveFromActuals(
            listOf(100.0, 150.0, 200.0),
            listOf(1200.0, 1500.0),
            listOf(1013.0)
        )
        assertTrue(solved in 0.050..0.200)
    }

    /**
     * #218: the logged channel the optimizer calls requestedMap is pssol_w (Me7LogFileContract
     * REQUESTED_PRESSURE_LABEL; ME7Logger "pssol_w {Sollsaugrohrdruck}"), the manifold setpoint BRLPSSOL computes
     * (me7-raw.txt l.130334-130337). plsol_w is pssol_w / vpsspls_w (l.130343) and is a separate channel. The fit
     * must therefore compare the model's pssol, (rlsol / fupsrl + pirg) / fpbrkds, with it, not pssol / vpsspls.
     *
     * Hand values: KFURL 0.110, ftbr(tans 20, tmot 96) = 0.878884, pirg 70 (pu 1013), fpbrkds 1.016:
     * rlsol 150 -> 1596.018 hPa, rlsol 200 -> 2105.058 hPa.
     */
    private fun pssolLog(): List<OptimizerCalculator.WotLogEntry> = (0 until 30).map { i ->
        val rl = 120.0 + i * 80.0 / 29.0
        val pssol = (rl / (0.110 * 0.878884) + 70.0) / 1.016
        OptimizerCalculator.WotLogEntry(
            rpm = 2000.0 + i * 130.0, requestedLoad = rl, actualLoad = rl,
            requestedMap = pssol, actualMap = pssol, barometricPressure = 1013.0,
            wgdc = 50.0, throttleAngle = 90.0
        )
    }

    @Test
    fun `solve recovers the KFURL that generated the logged pssol_w (#218)`() {
        val result = KfurlSolver.solve(pssolLog())

        assertEquals(0.110, result.optimalKfurl, 0.0005, "scalar KFURL")
        val perRpm = result.perRpmKfurl
        assertNotNull(perRpm, "30 rows over 2000..5800 rpm are enough for the per-rpm fit")
        for ((rpm, value) in perRpm!!.rpmValues) {
            assertEquals(0.110, value, 0.0005, "per-rpm KFURL at $rpm rpm")
        }
    }
}
