package domain.model.openloopfueling

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Exact-value regressions for the open-loop raw-lambda formula.
 *
 * ME7 GK fuel chain (ME7 FR, me7-internal/me7/me7-raw.txt, lines
 * 158173-158191; fr_w 158184-158185, fra_w 158188-158189): injected fuel is the
 * relative fuel mass times fr · fra, so the lambda the base calibration alone
 * would have produced is the measured lambda times that factor:
 *   rawAfr = afr · fr · fra
 * The code used to compute afr / (1 − ((fr−1) + (fra−1))) — a sum of the trim
 * deviations, wrong beyond first order (~0.5% high at fr=1.02, fra=1.05).
 *
 * This class deliberately uses ONLY master-era API (no rka/transient channels),
 * so the verify gate can compile and run it with src/main reverted: the product
 * regression comes out CAUGHT; the neutral control passes both sides. The
 * additive-adaptation and transient-filter tests (new API) live in
 * OpenLoopProductFormulaTest.
 *
 * The pull holds every channel constant with its edge samples parked at 0.5 V
 * (outside every bin window), so mean = mode = the constant correction and the
 * pipeline output is exactly orig × (1 + c) with c = rawAfr / targetLambda − 1,
 * derived by hand from the FR semantics.
 */
class OpenLoopProductRegressionTest {

    private val voltages = arrayOf(1.6, 2.0, 2.4, 2.8)
    private val kgH = arrayOf(20.0, 60.0, 140.0, 260.0)

    private fun corrected(stft: Double, ltft: Double, afr: Double, targetLambda: Double): Map3d {
        val n = 100
        // findEndOfLog ends the pull at n−1, so the extracted sublist is [0, n−1)
        // and its edge indices are 0 and n−2 — park those at 0.5 V.
        val maf = List(n) { if (it == 0 || it >= n - 2) 0.5 else 2.0 }
        val me7Log = mapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(0.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { stft },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { ltft },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to maf,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 81.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 160.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { targetLambda },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 12.0 },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 180.0 },
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to emptyList<Double>()
        )
        val afrLog = mapOf(
            AfrLogFileContract.TIMESTAMP to List(n) { it * 0.1 },
            AfrLogFileContract.RPM_HEADER to List(n) { 3000.0 },
            AfrLogFileContract.AFR_HEADER to List(n) { afr },
            AfrLogFileContract.TPS_HEADER to List(n) { 81.0 },
            AfrLogFileContract.BOOST_HEADER to List(n) { 10.0 }
        )
        val mlhfm = Map3d(emptyArray(), voltages, Array(kgH.size) { arrayOf(kgH[it]) })
        val manager = OpenLoopMlhfmCorrectionManager(
            minThrottleAngle = 80.0, minRpm = 0.0,
            minPointsMe7 = 50, minPointsAfr = 50, maxAfr = 20.0
        )
        manager.correct(listOf(AlignedLogs(me7Log, afrLog, 0.0)), mlhfm)
        val correction = manager.openLoopCorrection
        assertNotNull(correction, "Correction should be produced")
        return correction.correctedMlhfm
    }

    private fun assertAllBins(corrected: Map3d, factorOnOrig: Double, label: String) {
        for (i in kgH.indices) {
            val expected = kgH[i] * factorOnOrig
            val actual = corrected.zAxis[i][0]
            assertTrue(abs(actual - expected) <= abs(expected) * 1e-6,
                "$label: corrected MLHFM[$i] expected ${kgH[i]} × $factorOnOrig = $expected, got $actual")
        }
    }

    @Test
    fun `raw lambda scales measured lambda by the product of the trims`() {
        val stft = 1.02; val ltft = 1.05; val afr = 12.0; val target = 0.85
        val c = (afr / 14.7) * stft * ltft / target - 1
        // The old sum formula gives (afr/14.7)/(1−0.07)/0.85 − 1 — ~0.5% higher.
        assertAllBins(corrected(stft, ltft, afr, target), 1 + c, "product of trims")
    }

    @Test
    fun `neutral trims leave measured lambda as the raw lambda`() {
        // Control: fr = fra = 1 makes the sum and product formulas coincide, so this
        // passes before AND after the fix.
        val afr = 12.0; val target = 0.85
        val c = (afr / 14.7) / target - 1
        assertAllBins(corrected(1.0, 1.0, afr, target), 1 + c, "neutral trims")
    }
}
