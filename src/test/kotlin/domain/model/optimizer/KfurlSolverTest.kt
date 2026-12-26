package domain.model.optimizer

import domain.math.map.Map3d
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

    @Test
    fun `solveFromMeasuredPressure and buildSuggestedMap preserve zero cells and apply kfurlZScale`() {
        // Hand-derived FR BGSRM l.54322 oracle: rl = (ps * 1.016 - 70 * pu / 1013) * kfurl(rpm) * ftbr
        // ftbr(tans=20, tmot=96) = 273 / (20 + 76 * 0.02 + 273) * (20 + 673.425) / 731.334 = 0.87888407
        val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334
        fun trueKfurl(rpm: Double): Double {
            val t = ((rpm - 2250.0) / (5750.0 - 2250.0)).coerceIn(0.0, 1.0)
            return 0.112 + t * (0.098 - 0.112)
        }
        val samples = (0 until 80).map { i ->
            val bin = i / 10
            val center = 2250.0 + 500.0 * bin
            val rpm = center - 90.0 + 20.0 * (i % 10)
            val ps = 1200.0 + 10.0 * i
            val pu = if (i % 2 == 0) 1013.0 else 920.0
            val rl = (ps * 1.016 - 70.0 * pu / 1013.0) * trueKfurl(rpm) * ftbr
            KfurlSolver.MeasuredPressureSample(
                rpm = rpm, actualLoadPct = rl, manifoldPressureHpa = ps, baroHpa = pu, throttleDeg = 90.0, iatC = 20.0
            )
        }

        val solved = KfurlSolver.solveFromMeasuredPressure(samples, currentKfurl = 0.106, kfprgHpa = 70.0)
        assertNotNull(solved)
        val perRpm = solved!!.perRpmKfurl?.rpmValues
        assertNotNull(perRpm)

        // 6x10 stock 551M KFURL layout: rows 0..2 active (0.106), rows 3..5 disabled (0.0)
        val rpms = arrayOf(680.0, 1000.0, 1520.0, 2250.0, 3000.0, 3750.0, 4500.0, 5250.0, 5750.0, 6520.0)
        val cams = arrayOf(0.0, 5.0, 10.0, 15.0, 20.0, 25.0)
        val z = Array(6) { r -> Array(10) { if (r < 3) 0.106 else 0.0 } }
        val currentMap = Map3d(rpms, cams, z)

        val nativeSuggested = KfurlSolver.buildSuggestedMap(currentMap, solved.optimalKfurl, perRpm, kfurlZScale = 1.0)
        for (r in 3..5) {
            for (c in 0 until 10) {
                assertEquals(0.0, nativeSuggested.zAxis[r][c], 0.0, "disabled cell ($r,$c) must remain 0.0")
            }
        }
        assertEquals(0.112, nativeSuggested.zAxis[0][3], 0.001, "2250 rpm active cell")
        assertEquals(0.098, nativeSuggested.zAxis[0][8], 0.001, "5750 rpm active cell")

        // 5120 native-XDF view: kfurlZScale = 0.5 -> table engineering values double (0.224..0.196)
        val scaled5120 = KfurlSolver.buildSuggestedMap(currentMap, solved.optimalKfurl, perRpm, kfurlZScale = 0.5)
        assertEquals(0.224, scaled5120.zAxis[0][3], 0.002, "5120 2250 rpm doubled")
        assertEquals(0.196, scaled5120.zAxis[0][8], 0.002, "5120 5750 rpm doubled")
        assertEquals(0.0, scaled5120.zAxis[4][3], 0.0, "disabled cell stays 0.0 in 5120 mode")
    }

    /**
     * A pull that ends at 6040 rpm leaves one row in the 6000..6500 bin. That is no fit: the curve's top stays the
     * engine's, and is not drawn down towards the value the whole rev range pools to.
     */
    @Test
    fun `a bin of one row beyond the pull does not drag the top of the curve to the pooled value`() {
        val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334
        fun kfurlAt(rpm: Double) = if (rpm < 3500.0) 0.095 else 0.115
        val rpms = (0 until 100).map { 2000.0 + 40.0 * it } + 6040.0
        val samples = rpms.mapIndexed { i, rpm ->
            val ps = 1000.0 + 10.0 * (i * 7 % 101)
            KfurlSolver.MeasuredPressureSample(
                rpm = rpm, actualLoadPct = (ps * 1.016 - 70.0) * kfurlAt(rpm) * ftbr,
                manifoldPressureHpa = ps, baroHpa = 1013.0
            )
        }
        val result = KfurlSolver.solveFromMeasuredPressure(samples, kfprgHpa = 70.0)!!
        val file = Map3d(arrayOf(2500.0, 5000.0, 6000.0), arrayOf(0.0), arrayOf(arrayOf(0.106, 0.106, 0.106)))

        val built = KfurlSolver.buildSuggestedMap(file, result.optimalKfurl, result.perRpmKfurl?.rpmValues)

        assertEquals(0.095, built.zAxis[0][0], 0.0011, "2500 rpm")
        assertEquals(0.115, built.zAxis[0][1], 0.0011, "5000 rpm")
        assertEquals(0.115, built.zAxis[0][2], 0.0011, "6000 rpm")
    }
}
